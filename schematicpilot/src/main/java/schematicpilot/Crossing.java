package schematicpilot;

import java.util.function.Function;

import net.minecraft.client.Minecraft;

/** Carries on with something on the other side of a portal, where the player and the world are new to the game. */
final class Crossing {
	private static final int SETTLE = 40;
	private static final int LONGEST = 1200;

	private static Function<Pilot, Task> next;
	private static int settled;
	private static int waited;

	private Crossing() {
	}

	static void begin(Function<Pilot, Task> task) {
		next = task;
		settled = 0;
		waited = 0;
	}

	/** Between two worlds, or just out of the portal. */
	static boolean active() {
		return next != null;
	}

	static boolean cancel() {
		boolean was = next != null;
		next = null;
		return was;
	}

	static void onTick(Minecraft mc) {
		if (next == null) {
			return;
		}
		if (mc.player == null || mc.level == null || mc.player.isDeadOrDying() || ++waited > LONGEST) {
			next = null;
			Pilot.keepRunning(mc, false);
			return;
		}
		if (mc.gui.screen() != null || mc.gui.overlay() != null || !mc.level.isLoaded(mc.player.blockPosition()) || ++settled < SETTLE) {
			return;
		}
		Function<Pilot, Task> task = next;
		next = null;
		Portals.look(mc);
		Pilot.start(mc, task, true);
	}
}