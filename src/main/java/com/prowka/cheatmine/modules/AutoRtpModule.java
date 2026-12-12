package com.prowka.cheatmine.modules;

import com.prowka.cheatmine.AutoBaritoneAddon;
import com.prowka.cheatmine.DiagLog;
import com.prowka.cheatmine.MainLog;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.PlayerUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;

import java.util.*;

/**
 * AutoRTP: AutoLog logic, but instead of disconnecting it runs a chat command
 * (by default /rtp). Mirrors Meteor's AutoLog ordering:
 *   1) low health, 2) nearby players (only-trusted), 3) nearby selected entities.
 *
 * AutoLog disconnects once, so it never needs anti-spam protection. AutoRTP keeps
 * running, therefore every trigger is edge-latched: it fires when a threat first
 * appears, stays quiet while the same threat is still there, and only retries
 * after "cooldown" seconds (in case the command did not work on the server).
 * New threats always fire immediately (global minimum: 1 second between commands).
 */
public class AutoRtpModule extends Module {
    private static final int MIN_SEND_INTERVAL_TICKS = 20; // never send more often than 1/s

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgPlayers = settings.createGroup("Players");
    private final SettingGroup sgHealth = settings.createGroup("Health");
    private final SettingGroup sgEntities = settings.createGroup("Entities");

    // ---------------------------------------------------------------
    // General
    // ---------------------------------------------------------------

    private final Setting<String> command = sgGeneral.add(new StringSetting.Builder()
        .name("command")
        .description("Команда для триггеров Players и Entities. Слэш необязателен: /rtp и rtp — одно и то же. Строка с # (например #stop) уйдёт как Baritone-команда в чат.")
        .defaultValue("/rtp")
        .wide()
        .build()
    );

    private final Setting<Integer> cooldown = sgGeneral.add(new IntSetting.Builder()
        .name("cooldown")
        .description("Секунды, через которые та же самая ситуация повторит команду (если /rtp не сработала). Новые угрозы срабатывают сразу, минимум 1 секунда между любыми командами.")
        .defaultValue(10)
        .range(0, 120)
        .sliderRange(0, 120)
        .build()
    );

    private final Setting<Boolean> toggleOff = sgGeneral.add(new BoolSetting.Builder()
        .name("toggle-off")
        .description("Выключать AutoRTP после первой отправки команды (как toggle-off в AutoLog). По умолчанию выключено — модуль остаётся работать дальше.")
        .defaultValue(false)
        .build()
    );

    // ---------------------------------------------------------------
    // Players (AutoLog "only trusted" logic)
    // ---------------------------------------------------------------

    private final Setting<Boolean> detectPlayers = sgPlayers.add(new BoolSetting.Builder()
        .name("detect-players")
        .description("Срабатывать, когда в радиусе range появляется игрок.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> playerRange = sgPlayers.add(new IntSetting.Builder()
        .name("range")
        .description("Радиус поиска игроков (максимум 50).")
        .defaultValue(32)
        .range(1, 50)
        .sliderRange(1, 50)
        .visible(() -> detectPlayers.get())
        .build()
    );

    private final Setting<Boolean> ignoreFriends = sgPlayers.add(new BoolSetting.Builder()
        .name("Ignore Friends")
        .description("Не срабатывать на друзей из списка друзей Meteor (FriendsTab).")
        .defaultValue(true)
        .visible(() -> detectPlayers.get())
        .build()
    );

    // ---------------------------------------------------------------
    // Health
    // ---------------------------------------------------------------

    private final Setting<String> lowHealthCommand = sgHealth.add(new StringSetting.Builder()
        .name("When Health Is Low:")
        .description("Отдельная команда, которая отправится в чат при низком HP. Слэш необязателен. Если оставить пустым — используется основная command выше.")
        .defaultValue("/rtp")
        .wide()
        .build()
    );

    private final Setting<Integer> hearts = sgHealth.add(new IntSetting.Builder()
        .name("hearts")
        .description("Срабатывать, когда HP меньше или равно hearts x 2. Максимум 20 (осторожно: 20 сердец = срабатывание всегда). 0 = триггер выключен.")
        .defaultValue(5)
        .range(0, 20)
        .sliderRange(0, 20)
        .build()
    );

    // ---------------------------------------------------------------
    // Entities / mobs (AutoLog "Entities" logic)
    // ---------------------------------------------------------------

    private final Setting<Boolean> detectMobs = sgEntities.add(new BoolSetting.Builder()
        .name("detect-mobs")
        .description("Срабатывать, когда рядом выбранные мобы. Пустой список entities = выключено.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Set<EntityType<?>>> entities = sgEntities.add(new EntityTypeListSetting.Builder()
        .name("entities")
        .description("Мобы, при появлении которых в радиусе mob-range уходит команда. Можно выбрать любых сущностей.")
        .defaultValue(
            EntityType.ZOMBIE,
            EntityType.SKELETON,
            EntityType.CREEPER,
            EntityType.SPIDER,
            EntityType.CAVE_SPIDER,
            EntityType.ENDERMAN,
            EntityType.WITCH,
            EntityType.BLAZE,
            EntityType.GHAST,
            EntityType.PIGLIN,
            EntityType.WITHER_SKELETON,
            EntityType.WARDEN
        )
        .visible(() -> detectMobs.get())
        .build()
    );

    private final Setting<Boolean> useTotalCount = sgEntities.add(new BoolSetting.Builder()
        .name("use-total-count")
        .description("Считать суммарно всех выбранных мобов (combined-entity-threshold) или каждый тип по отдельности (individual-entity-threshold).")
        .defaultValue(true)
        .visible(() -> detectMobs.get())
        .build()
    );

    private final Setting<Integer> combinedEntityThreshold = sgEntities.add(new IntSetting.Builder()
        .name("combined-entity-threshold")
        .description("Минимальное суммарное количество выбранных мобов рядом для срабатывания. По умолчанию 1 — хватает любого одного.")
        .defaultValue(1)
        .min(1)
        .sliderMax(32)
        .visible(() -> detectMobs.get() && useTotalCount.get())
        .build()
    );

    private final Setting<Integer> individualEntityThreshold = sgEntities.add(new IntSetting.Builder()
        .name("individual-entity-threshold")
        .description("Минимальное количество мобов одного типа рядом для срабатывания.")
        .defaultValue(1)
        .min(1)
        .sliderMax(16)
        .visible(() -> detectMobs.get() && !useTotalCount.get())
        .build()
    );

    private final Setting<Integer> mobRange = sgEntities.add(new IntSetting.Builder()
        .name("mob-range")
        .description("Радиус от мобов (максимум 10).")
        .defaultValue(5)
        .range(1, 10)
        .sliderRange(1, 10)
        .visible(() -> detectMobs.get())
        .build()
    );

    // ---------------------------------------------------------------
    // State
    // ---------------------------------------------------------------

    private int ticksSinceSend = Integer.MAX_VALUE / 2;
    private boolean healthLatched;
    private boolean mobLatched;
    private final Set<UUID> handledPlayers = new HashSet<>();
    private final Map<EntityType<?>, Integer> entityCounts = new HashMap<>();
    private final Map<String, Long> warnThrottle = new HashMap<>();

    public AutoRtpModule() {
        super(AutoBaritoneAddon.CATEGORY, "AutoRTP", "Runs /rtp (or your command) instead of disconnecting: when a player or selected mobs are nearby, or your health is low. AutoLog logic, extended with a cooldown latch.");
    }

    @Override
    public void onActivate() {
        resetState();
        MainLog.log("[rtp] AutoRTP активирован: command='" + resolveMainCommand() + "'"
            + " playerRange=" + playerRange.get()
            + " ignoreFriends=" + ignoreFriends.get()
            + " hearts=" + hearts.get()
            + " detectMobs=" + detectMobs.get()
            + " mobRange=" + mobRange.get()
            + " cooldown=" + cooldown.get() + "s"
            + " toggleOff=" + toggleOff.get() + ".");
    }

    @Override
    public void onDeactivate() {
        resetState();
    }

    private void resetState() {
        ticksSinceSend = Integer.MAX_VALUE / 2;
        healthLatched = false;
        mobLatched = false;
        handledPlayers.clear();
        entityCounts.clear();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        try {
            onTickInternal(event);
        } catch (Throwable t) {
            DiagLog.logThrowable("AutoRtpModule.onTick", t);
        }
    }

    private void onTickInternal(TickEvent.Post event) {
        if (mc.player == null || mc.level == null || mc.getConnection() == null) return;

        if (ticksSinceSend < Integer.MAX_VALUE / 2) ticksSinceSend++;

        // Dead/dying or spectating: nothing to send, and respawn must start from a clean latch state.
        if (mc.player.isDeadOrDying() || mc.player.getHealth() <= 0.0f || mc.player.isSpectator()) {
            resetState();
            return;
        }

        // 1) Low health (AutoLog checks this first).
        if (checkLowHealth()) return;

        // 2) Nearby players (AutoLog "only trusted").
        if (checkPlayers()) return;

        // 3) Nearby selected entities / mobs (AutoLog "Entities").
        checkMobs();
    }

    // ---------------------------------------------------------------
    // Triggers. Each returns true when a command was actually sent.
    // ---------------------------------------------------------------

    private boolean checkLowHealth() {
        int heartsSetting = hearts.get();
        boolean low = heartsSetting > 0
            && mc.player.getHealth() / 2.0f <= heartsSetting;

        if (!low) {
            healthLatched = false;
            return false;
        }

        String cmd = resolveHealthCommand();
        if (cmd.isEmpty()) {
            warnThrottled("health-empty", "Команда при низком HP пуста, и основная command тоже пуста — отправлять нечего.");
            return false;
        }
        if (healthLatched && ticksSinceSend < cooldownTicks()) return false;

        float currentHearts = mc.player.getHealth() / 2.0f;
        if (fire(cmd, "Низкое HP: " + formatHearts(currentHearts) + " сердец (порог " + heartsSetting + ")")) {
            healthLatched = true;
            return true;
        }
        return false;
    }

    private boolean checkPlayers() {
        if (!detectPlayers.get()) return false;

        String cmd = resolveMainCommand();
        if (cmd.isEmpty()) {
            warnThrottled("main-empty", "Команда command пуста — отправлять нечего.");
            return false;
        }

        Set<UUID> present = new HashSet<>();
        Player firstPresent = null;
        Player firstUnhandled = null;

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (!(entity instanceof Player player)) continue;
            if (player == mc.player || !player.isAlive() || player.isSpectator()) continue;
            if (!PlayerUtils.isWithin(player, playerRange.get())) continue;
            if (ignoreFriends.get() && Friends.get().isFriend(player)) continue;

            present.add(player.getUUID());
            if (firstPresent == null) firstPresent = player;
            if (firstUnhandled == null && !handledPlayers.contains(player.getUUID())) firstUnhandled = player;
        }

        // Players who left the range are forgotten, so they can trigger again later.
        handledPlayers.retainAll(present);

        Player culprit = firstUnhandled != null ? firstUnhandled : firstPresent;
        if (culprit == null) return false;

        // A known player only re-triggers after the cooldown (possibly failed /rtp),
        // a brand new one triggers immediately.
        if (firstUnhandled == null && ticksSinceSend < cooldownTicks()) return false;

        double dist = PlayerUtils.distanceTo(culprit);
        String reason = "Рядом игрок: " + culprit.getName().getString() + " (" + Math.round(dist) + "м)";

        if (fire(cmd, reason)) {
            handledPlayers.add(culprit.getUUID());
            return true;
        }
        return false;
    }

    private boolean checkMobs() {
        if (!detectMobs.get()) return false;

        Set<EntityType<?>> selected = entities.get();
        if (selected.isEmpty()) {
            mobLatched = false;
            return false;
        }

        String cmd = resolveMainCommand();
        if (cmd.isEmpty()) {
            warnThrottled("main-empty", "Команда command пуста — отправлять нечего.");
            return false;
        }

        entityCounts.clear();
        int total = 0;

        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity == mc.player || !entity.isAlive()) continue;
            if (!PlayerUtils.isWithin(entity, mobRange.get())) continue;

            EntityType<?> type = entity.getType();
            if (!selected.contains(type)) continue;

            total++;
            entityCounts.merge(type, 1, Integer::sum);
        }

        boolean over;
        String detail;
        if (useTotalCount.get()) {
            over = total >= combinedEntityThreshold.get();
            detail = "Выбранных мобов рядом: " + total;
        } else {
            EntityType<?> hitType = null;
            int hitCount = 0;
            for (Map.Entry<EntityType<?>, Integer> entry : entityCounts.entrySet()) {
                if (entry.getValue() >= individualEntityThreshold.get()) {
                    hitType = entry.getKey();
                    hitCount = entry.getValue();
                    break;
                }
            }
            over = hitType != null;
            detail = over
                ? hitCount + " x " + hitType.getDescription().getString() + " рядом"
                : "Выбранных мобов рядом недостаточно";
        }

        if (!over) {
            mobLatched = false;
            return false;
        }
        if (mobLatched && ticksSinceSend < cooldownTicks()) return false;

        if (fire(cmd, detail)) {
            mobLatched = true;
            return true;
        }
        return false;
    }

    // ---------------------------------------------------------------
    // Sending
    // ---------------------------------------------------------------

    private boolean fire(String cmd, String reason) {
        if (cmd == null || cmd.isEmpty() || mc.getConnection() == null) return false;
        if (ticksSinceSend < MIN_SEND_INTERVAL_TICKS) return false;

        info("[AutoRTP] " + reason + " -> " + cmd);
        MainLog.log("[rtp] " + reason + " -> " + cmd);
        DiagLog.log("[rtp] " + reason + " -> " + cmd);
        sendChatOrCommand(cmd);
        ticksSinceSend = 0;

        if (toggleOff.get()) toggle();
        return true;
    }

    private String resolveMainCommand() {
        String value = command.get();
        return value == null ? "" : value.trim();
    }

    private String resolveHealthCommand() {
        String value = lowHealthCommand.get();
        String trimmed = value == null ? "" : value.trim();
        return trimmed.isEmpty() ? resolveMainCommand() : trimmed;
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

    private int cooldownTicks() {
        return Math.max(MIN_SEND_INTERVAL_TICKS, cooldown.get() * 20);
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
