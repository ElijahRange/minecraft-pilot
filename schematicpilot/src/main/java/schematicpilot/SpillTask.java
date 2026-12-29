package schematicpilot;

import net.minecraft.core.BlockPos;

/** Picks up what lies around where a chest stood. A creeper that goes off beside it scatters all of it, and after five minutes it is gone. */
final class SpillTask extends Task {
	private static final int AROUND = 9;
	private static final int CLOSE = 3;
	/** Until everything there has come into sight. */
	private static final int LOOK = 10;

	private final int before;
	private BlockPos place;
	private int looked;

	SpillTask(Pilot pilot) {
		super(pilot);
		before = bag.count(s -> true);
	}

	@Override
	String status() {
		return "Picking up what was in a chest that is gone";
	}

	@Override
	void tick() {
		if (collect(s -> true, AROUND)) {
			looked = 0;
			return;
		}
		if (bag.full()) {
			finish("Done: picked up " + (bag.count(s -> true) - before) + " things, and the bag is full.");
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				pilot.spilled.remove(place);
				place = null;
			}
			return;
		}
		if (place != null && ++looked > LOOK) {
			pilot.spilled.remove(place);
			place = null;
			lookAgain();
		}
		if (place != null) {
			return;
		}
		looked = 0;
		place = nearest(pilot.spilled.keySet());
		if (place == null) {
			finish("Done: picked up " + (bag.count(s -> true) - before) + " things.");
		} else if (terrain.feet().distSqr(place) > CLOSE * CLOSE) {
			walker.start(PathSearch.closer(place, CLOSE), true, Bag::scaffold);
		}
	}
}