package com.prowka.cheatmine.hud;

import com.prowka.cheatmine.AutoBaritoneAddon;
import com.prowka.cheatmine.modules.AutoSkidModule;
import meteordevelopment.meteorclient.systems.hud.HudElement;
import meteordevelopment.meteorclient.systems.hud.HudElementInfo;
import meteordevelopment.meteorclient.systems.hud.HudRenderer;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.render.color.Color;

public class AutoSkidHud extends HudElement {
    public static final HudElementInfo<AutoSkidHud> INFO = new HudElementInfo<>(
        AutoBaritoneAddon.HUD_GROUP,
        "AutoSkid",
        "Displays the state of the AutoSkid module.",
        AutoSkidHud::new
    );

    public AutoSkidHud() {
        super(INFO);
    }

    @Override
    public void render(HudRenderer renderer) {
        AutoSkidModule module = Modules.get().get(AutoSkidModule.class);
        String state = module == null ? "N/A" : module.getHudState();
        String target = module == null ? "" : module.getHudTarget();
        String text = target.isEmpty() ? "AutoSkid: " + state : "AutoSkid: " + state + " @" + target;

        setSize(renderer.textWidth(text, true), renderer.textHeight(true));
        renderer.quad(x, y, getWidth(), getHeight(), Color.LIGHT_GRAY);
        renderer.text(text, x, y, Color.WHITE, true);
    }
}