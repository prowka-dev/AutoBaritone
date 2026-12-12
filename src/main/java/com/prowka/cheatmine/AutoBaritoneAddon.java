/*
 * AutoBaritone addon for Meteor Client.
 * Decompiled/reconstructed sources.
 */
package com.prowka.cheatmine;

import com.mojang.logging.LogUtils;
import com.prowka.cheatmine.hud.AutoSkidHud;
import com.prowka.cheatmine.modules.AutoDropModule;
import com.prowka.cheatmine.modules.AutoFixModule;
import com.prowka.cheatmine.modules.AutoHealModule;
import com.prowka.cheatmine.modules.AutoRtpModule;
import com.prowka.cheatmine.modules.AutoSkidModule;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.hud.Hud;
import meteordevelopment.meteorclient.systems.hud.HudGroup;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;
import org.slf4j.Logger;

public class AutoBaritoneAddon extends MeteorAddon {
    public static final Logger LOG = LogUtils.getLogger();
    public static final Category CATEGORY = new Category("AutoBaritone");
    public static final HudGroup HUD_GROUP = new HudGroup("AutoBaritone");

    @Override
    public void onInitialize() {
        LOG.info("Initializing AutoBaritone");

        Modules.get().add(new AutoSkidModule());
        Modules.get().add(new AutoDropModule());
        Modules.get().add(new AutoRtpModule());
        Modules.get().add(new AutoFixModule());
        Modules.get().add(new AutoHealModule());

        Hud.get().register(AutoSkidHud.INFO);
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "com.prowka.cheatmine";
    }
}
