package pilotmenu;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

public final class PilotMenuClient implements ClientModInitializer {
	static final KeyMapping OPEN = new KeyMapping("key.pilotmenu.open", InputConstants.KEY_V, KeyMapping.Category.MISC);

	@Override
	public void onInitializeClient() {
		KeyMappingHelper.registerKeyMapping(OPEN);
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("pilotmenu", "job"), JobHud::draw);
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			if (!overlay) {
				Answers.hear(message.getString());
			}
		});
		ClientTickEvents.END_CLIENT_TICK.register(PilotMenuClient::tick);
	}

	private static void tick(Minecraft mc) {
		boolean pressed = false;
		while (OPEN.consumeClick()) {
			pressed = true;
		}
		// A bot opens chests now and then. The menu must not push such a window away, so it waits for the next press.
		if (pressed && mc.player != null && mc.gui.screen() == null) {
			mc.gui.setScreen(new MenuScreen());
		}
		if (mc.player != null && mc.gui.screen() == null) {
			// So that the time a job takes also counts while nothing is shown.
			for (Side side : Side.values()) {
				Bots.state(side);
			}
		}
	}
}
