package taskpilot;

import net.minecraft.world.level.Level;

/**
 * After a long job ended by itself. Nobody may be at the keyboard, and a player left standing around gets killed sooner
 * or later. Stays on guard for a moment in case somebody is there, and then the pilot takes them out of the world.
 */
final class SafeExit extends Task {
	private static final int WAIT = 600;

	/** What ended the job. */
	final String reason;
	private int ticks;

	SafeExit(Pilot pilot, String reason) {
		super(pilot);
		this.reason = reason;
	}

	/** Call once a tick. True when it is time to go, which is right away when something hurts the player. */
	boolean due() {
		return ++ticks > WAIT || terrain.player.hurtTime > 0;
	}

	int secondsLeft() {
		return Math.max(0, WAIT - ticks) / 20;
	}

	/** In the End it may stand on a narrow bridge, where fleeing or jumping would be worse than waiting. */
	@Override
	boolean selfReliant() {
		return terrain.level.dimension() == Level.END;
	}

	@Override
	void tick() {
		pilot.controls.sneak = selfReliant();
	}

	@Override
	String status() {
		return "Leaving in " + secondsLeft() + " s to keep you safe. Press the stop key to stay";
	}
}
