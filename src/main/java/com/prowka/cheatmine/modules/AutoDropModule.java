package com.prowka.cheatmine.modules;

import com.prowka.cheatmine.AutoBaritoneAddon;
import com.prowka.cheatmine.DiagLog;
import com.prowka.cheatmine.MainLog;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;

import java.util.List;

public class AutoDropModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<List<Item>> exceptions = sgGeneral.add(new ItemListSetting.Builder()
        .name("exceptions")
        .description("Items to KEEP / exceptions. Everything else in the inventory is dropped. Empty list = drop everything.")
        .defaultValue()
        .build()
    );

    private final Setting<Boolean> keepAutoSkidItems = sgGeneral.add(new BoolSetting.Builder()
        .name("keep-autoskid-items")
        .description("Не дропать предметы из exceptions модуля AutoSkid. Свои exceptions AutoDrop при этом работают как обычно — списки складываются.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Boolean> dropHotbar = sgGeneral.add(new BoolSetting.Builder()
        .name("drop-hotbar")
        .description("Also drop items from the hotbar (slots 0-8), except kept ones.")
        .defaultValue(false)
        .build()
    );

    private final Setting<Integer> delay = sgGeneral.add(new IntSetting.Builder()
        .name("delay")
        .description("Delay in ticks between each drop check.")
        .defaultValue(10)
        .range(1, 40)
        .sliderRange(1, 40)
        .build()
    );

    private int timer;

    public AutoDropModule() {
        super(AutoBaritoneAddon.CATEGORY, "AutoDrop", "Drops everything from your inventory except the selected items.");
    }

    @Override
    public void onActivate() {
        MainLog.ensureCreated();
        timer = 0;
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        try {
            onTickInternal(event);
        } catch (Throwable t) {
            DiagLog.logThrowable("AutoDropModule.onTick", t);
        }
    }

    private void onTickInternal(TickEvent.Pre event) {
        if (mc.player == null) return;

        // Never drop from the death screen: with keepInventory the server would
        // happily accept drop packets for items you are about to respawn with.
        if (mc.player.isDeadOrDying() || mc.player.getHealth() <= 0.0f) return;

        // AFK safety: never drop while a chest is open (AutoSkid is depositing)
        // and never while AutoSkid is in the middle of a deposit episode.
        if (mc.player.containerMenu instanceof ChestMenu) return;
        AutoSkidModule skid = Modules.get().get(AutoSkidModule.class);
        if (skid != null && skid.getState() != AutoSkidModule.State.IDLE) return;

        if (timer > 0) {
            timer--;
            return;
        }

        timer = delay.get();
        int startSlot = dropHotbar.get() ? 0 : 9;

        for (int i = startSlot; i < 36; i++) {
            var stack = mc.player.getInventory().getItem(i);
            if (stack.isEmpty() || isKept(stack.getItem(), skid)) continue;

            InvUtils.drop().slot(i);
            MainLog.log("[drop] slot=" + i + " " + BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount());
            DiagLog.log("[drop] slot=" + i + " " + BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount());
            return;
        }
    }

    /** Own exceptions first, then (optionally) the AutoSkid keep list as well. */
    private boolean isKept(Item item, AutoSkidModule skid) {
        if (exceptions.get().contains(item)) return true;
        return keepAutoSkidItems.get() && skid != null && skid.isKeptItem(item);
    }
}
