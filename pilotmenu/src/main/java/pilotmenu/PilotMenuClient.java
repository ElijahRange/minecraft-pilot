package pilotmenu;

import java.util.HashMap;
import java.util.Map;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import pilotlive.Host;
import pilotlive.Live;
import pilotlive.Work;

/** Hooks into the game only in {@link #begin}, so that another version can take over while it runs. */
public final class PilotMenuClient implements ClientModInitializer, Work {
	static KeyMapping open;
	private static Host host;

	@Override
	public void onInitializeClient() {
		Live.run("pilotmenu", this);
	}

	@Override
	public void begin(Host to) {
		host = to;
		open = to.key("key.pilotmenu.open", InputConstants.KEY_V);
		to.hud(JobHud::draw);
		to.heard(message -> Answers.hear(message.getString()));
		to.endTick(PilotMenuClient::tick);
	}

	/** The menu catches its own mistakes. In its first minute a new version makes way for the old one then. */
	static void failed(Throwable error) {
		if (host != null) {
			host.failed(error);
		}
	}

	private static void tick(Minecraft mc) {
		boolean pressed = false;
		while (open.consumeClick()) {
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

	// ---- Another version of this mod, while the game runs

	/** Nobody wants the menu to close while clicking through it. */
	@Override
	public boolean calm(Minecraft mc) {
		return !(mc.gui.screen() instanceof MenuScreen);
	}

	@Override
	public Map<String, Object> handOver(Minecraft mc) {
		if (mc.gui.screen() instanceof MenuScreen) {
			mc.gui.setScreen(null);
		}
		Memory.get().save();
		Map<String, Object> left = new HashMap<>();
		Answers.handOver(left);
		Bots.handOver(left);
		return left;
	}

	@Override
	public void takeOver(Minecraft mc, Map<String, Object> left) {
		Memory.again();
		JobHud.again();
		Answers.takeOver(left);
		Bots.takeOver(left);
	}

	@Override
	public void end() {
		host = null;
	}
}
