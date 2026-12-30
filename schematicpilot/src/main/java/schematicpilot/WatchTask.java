package schematicpilot;

/** Nothing to do but to keep watch, for a version of the mod that takes over after the work is done. */
final class WatchTask extends Task {
	WatchTask(Pilot pilot) {
		super(pilot);
		pilot.watching = true;
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	String status() {
		return "Keeping watch until you take over";
	}

	@Override
	void tick() {
	}
}
