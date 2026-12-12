package com.prowka.cheatmine.modules;

import com.prowka.cheatmine.AutoBaritoneAddon;
import com.prowka.cheatmine.DiagLog;
import com.prowka.cheatmine.MainLog;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.world.item.ItemStack;

/**
 * AutoFix: watches the durability of the item in the main hand. When the
 * remaining durability falls to (or below) the configured percentage of the
 * item's maximum, it runs a command (by default /fix all).
 *
 * After sending, it waits "cooldown" seconds before it may fire again for the
 * same damaged item: if the server-side fix worked, the damage value syncs back
 * and the condition clears; if it did not (no permission, server cooldown),
 * repeating every few seconds is safe instead of spamming every tick.
 */
public class AutoFixModule extends Module {
    private static final int MIN_SEND_INTERVAL_TICKS = 20;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<String> command = sgGeneral.add(new StringSetting.Builder()
        .name("command")
        .description("Команда при низкой прочности предмета в руке. Слэш необязателен: /fix all и fix all — одно и то же.")
        .defaultValue("/fix all")
        .wide()
        .build()
    );

    private final Setting<Integer> threshold = sgGeneral.add(new IntSetting.Builder()
        .name("durability-percent")
        .description("Срабатывать, когда оставшаяся прочность предмета в главной руке падает до этого процента от максимальной (или ниже). 0 = выключено.")
        .defaultValue(20)
        .range(0, 100)
        .sliderRange(0, 100)
        .build()
    );

    private final Setting<Integer> cooldown = sgGeneral.add(new IntSetting.Builder()
        .name("cooldown")
        .description("Секунды между повторными отправками, пока предмет всё ещё повреждён (если /fix не сработала). Минимум 1 секунда.")
        .defaultValue(10)
        .range(0, 120)
        .sliderRange(0, 120)
        .build()
    );

    private int cooldownLeft;

    public AutoFixModule() {
        super(AutoBaritoneAddon.CATEGORY, "AutoFix", "Runs /fix all when the durability of the item in your main hand falls below a configured percentage.");
    }

    @Override
    public void onActivate() {
        cooldownLeft = 0;
        MainLog.log("[fix] AutoFix активирован: command='" + resolveCommand() + "'"
            + " threshold=" + threshold.get() + "% cooldown=" + cooldown.get() + "s.");
    }

    @Override
    public void onDeactivate() {
        cooldownLeft = 0;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        try {
            onTickInternal(event);
        } catch (Throwable t) {
            DiagLog.logThrowable("AutoFixModule.onTick", t);
        }
    }

    private void onTickInternal(TickEvent.Post event) {
        if (mc.player == null || mc.level == null || mc.getConnection() == null) return;
        if (mc.player.isDeadOrDying() || mc.player.getHealth() <= 0.0f || mc.player.isSpectator()) return;

        if (cooldownLeft > 0) cooldownLeft--;

        int percent = threshold.get();
        if (percent <= 0) return;

        ItemStack stack = mc.player.getMainHandItem();
        if (stack.isEmpty() || !stack.isDamageableItem()) return;

        int maxDamage = stack.getMaxDamage();
        if (maxDamage <= 0) return;

        int remaining = maxDamage - stack.getDamageValue();
        if (remaining <= 0) return;

        float remainingPercent = remaining * 100.0f / maxDamage;
        if (remainingPercent > percent) return;

        if (cooldownLeft > 0) return;

        String cmd = resolveCommand();
        if (cmd.isEmpty()) return;

        if (fire(cmd, "Прочность предмета в руке: " + Math.round(remainingPercent) + "% (" + remaining + "/" + maxDamage + ")")) {
            cooldownLeft = Math.max(MIN_SEND_INTERVAL_TICKS, cooldown.get() * 20);
        }
    }

    private boolean fire(String cmd, String reason) {
        info("[AutoFix] " + reason + " -> " + cmd);
        MainLog.log("[fix] " + reason + " -> " + cmd);
        DiagLog.log("[fix] " + reason + " -> " + cmd);
        sendChatOrCommand(cmd);
        return true;
    }

    private String resolveCommand() {
        String value = command.get();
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
}
