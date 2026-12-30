package pilotmenu;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/** A small sign on the screen while a bot works: what it does, how far it is and for how long. */
final class JobHud {
	private static final int WIDTH = 150;

	private JobHud() {
	}

	private static boolean broken;

	static void again() {
		broken = false;
	}

	/** Runs in every frame of the game, so a mistake in here only costs the sign. */
	static void draw(GuiGraphicsExtractor g) {
		if (broken) {
			return;
		}
		try {
			signs(g);
		} catch (RuntimeException | LinkageError e) {
			if (System.getProperty("taskpilot.test") != null) {
				throw e;
			}
			broken = true;
			e.printStackTrace(System.out);
			PilotMenuClient.failed(e);
		}
	}

	private static void signs(GuiGraphicsExtractor g) {
		Minecraft mc = Minecraft.getInstance();
		Memory memory = Memory.get();
		if (!memory.display || mc.player == null || mc.gui.hud.isHidden() || mc.gui.screen() instanceof MenuScreen || mc.gui.hud.getDebugOverlay().showDebugScreen()) {
			return;
		}
		boolean right = memory.corner % 2 == 1;
		boolean low = memory.corner >= 2;
		// The effects of potions are at the top right, and the chat is at the bottom left.
		int y = low ? g.guiHeight() - (right ? 6 : 50) : right && !mc.player.getActiveEffects().isEmpty() ? 56 : 6;
		for (Side side : Side.values()) {
			Bots.State state = Bots.state(side);
			if (state.busy()) {
				int h = sign(g, mc.font, side, state, right ? g.guiWidth() - WIDTH - 6 : 6, y, low);
				y += low ? -h - 4 : h + 4;
			}
		}
	}

	private static int sign(GuiGraphicsExtractor g, Font font, Side side, Bots.State state, int x, int y, boolean up) {
		List<String> lines = new ArrayList<>(font.getSplitter().splitLines(state.status(), WIDTH - 14, net.minecraft.network.chat.Style.EMPTY).stream().map(t -> t.getString(net.minecraft.network.chat.FormattedText.DEFAULT_MAX_ITERATION)).toList());
		if (lines.size() > 2) {
			String second = lines.get(1);
			lines = List.of(lines.getFirst(), font.plainSubstrByWidth(second, WIDTH - 24) + "...");
		}
		boolean bar = state.part() >= 0;
		int h = 17 + lines.size() * 10 + (bar ? 7 : 0);
		int top = up ? y - h : y;
		g.fill(x, top, x + WIDTH, top + h, 0xB0101318);
		g.fill(x, top, x + 2, top + h, side.color);
		g.text(font, side == Side.PILOT ? "Pilot" : "Builder", x + 7, top + 4, side.color, true);
		String time = state.running() ? Words.time(Bots.seconds(side)) : "";
		g.text(font, time, x + WIDTH - 5 - font.width(time), top + 4, Look.SOFT, true);
		int at = top + 15;
		for (String line : lines) {
			g.text(font, line, x + 7, at, Look.TEXT, true);
			at += 10;
		}
		if (bar) {
			int w = WIDTH - 12;
			g.fill(x + 7, at + 1, x + 7 + w, at + 4, 0xFF000000);
			g.fill(x + 7, at + 1, x + 7 + Math.round(w * state.part()), at + 4, side.color);
		}
		return h;
	}
}
