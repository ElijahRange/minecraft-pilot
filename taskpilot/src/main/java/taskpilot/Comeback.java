package taskpilot;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/** Gets a long job going again after the player died: respawns, and then sends them back for their things. */
final class Comeback {
	private static final int DEATHS_ALLOWED = 2;
	private static final int HOUR = 72000;
	private static final int BEFORE_RESPAWN = 30;
	private static final int TRY_AGAIN = 100;
	private static final int DEAD_LIMIT = 600;
	/** Time for the world around the bed to arrive. */
	private static final int SETTLE = 40;

	private static final List<Long> DEATHS = new ArrayList<>();
	private static Comeback pending;

	private final Area area;
	private final BlockPos spot;
	private final int carried;
	private final Level level;
	private int dead;
	private int alive;

	private Comeback(Area area, BlockPos spot, int carried, Level level) {
		this.area = area;
		this.spot = spot;
		this.carried = carried;
		this.level = level;
	}

	/** For when the player starts a job themselves. */
	static void forget() {
		DEATHS.clear();
		pending = null;
	}

	static boolean active() {
		return pending != null;
	}

	/** spot: where the things are. carried: how many items there should be. */
	static void begin(Minecraft mc, Area area, BlockPos spot, int carried) {
		long now = mc.level.getGameTime();
		DEATHS.removeIf(t -> t > now || now - t > HOUR);
		DEATHS.add(now);
		String died = "I died at " + mc.player.blockPosition().toShortString() + ".";
		if (mc.level.getLevelData().isHardcore()) {
			Pilot.leaveWorld(mc, died);
			return;
		}
		if (DEATHS.size() > DEATHS_ALLOWED) {
			// Items on the ground don't vanish while nobody is near them, so leaving also keeps them.
			Pilot.leaveWorld(mc, died + " That was " + DEATHS.size() + " times within an hour, so I stopped. Your things are at " + spot.toShortString() + ".");
			return;
		}
		Pilot.say(mc, died + " I'll respawn and go back for your things.");
		pending = new Comeback(area, spot, carried, mc.level);
	}

	static void tick(Minecraft mc) {
		Comeback now = pending;
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null) {
			pending = null;
			Pilot.restorePause(mc);
			return;
		}
		if (player.isDeadOrDying()) {
			now.alive = 0;
			if (++now.dead > DEAD_LIMIT) {
				pending = null;
				Pilot.leaveWorld(mc, "I died and could not respawn. Your things are at " + now.spot.toShortString() + ".");
			} else if (now.dead % TRY_AGAIN == BEFORE_RESPAWN) {
				player.respawn();
			}
			return;
		}
		if (++now.alive < SETTLE || mc.gui.screen() != null) {
			return;
		}
		pending = null;
		if (mc.level != now.level) {
			Pilot.leaveWorld(mc, "I died and respawned in another dimension, so I can't go back. Your things are at " + now.spot.toShortString() + ".");
			return;
		}
		Pilot.carryOn(mc, pilot -> new Fetch(pilot, now.area, now.spot, now.carried));
	}
}
