package schematicpilot;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;

/** Flies to where the land has what it wants, gathers it there, and goes on to the next place when there is no more. */
final class FarTask extends Task {
	private static final int NEAR = 40;
	private static final int MAX_PLACES = 6;
	private static final int CLOSE_BY = 1200;
	/** What is around has to come from the server first. */
	private static final int CHUNKS = 5;
	private static final int LOOK = 40;
	private static final int LONGEST = 300;

	private final Abroad abroad;
	private final String item;
	private final Item what;
	private final int wanted;
	private final int before;
	private Abroad.Spot spot;
	private Task part;
	private boolean there;
	private int looked;
	private int places;

	FarTask(Pilot pilot, Abroad abroad, String item, int wanted) {
		super(pilot);
		this.abroad = abroad;
		this.item = item;
		this.what = Rules.item(item);
		this.wanted = wanted;
		this.before = count();
		terrain.abroad = true;
	}

	private int count() {
		return bag.count(s -> s.is(what));
	}

	private int gained() {
		return count() - before;
	}

	@Override
	String check() {
		return abroad.best(item, wanted, terrain.feet()) == null ? "No more " + item + " anywhere I know of. Gathered 0." : null;
	}

	@Override
	String status() {
		return (spot == null ? "Looking for a place with " + item : there ? "At " + spot.source().place() + " " + spot.pos().getX() + " " + spot.pos().getZ() : "On my way to " + spot.source().place() + " for "
				+ wanted + " " + item) + (part == null ? "" : ": " + part.status());
	}

	@Override
	boolean longRunning() {
		return true;
	}

	@Override
	void tick() {
		if (part != null) {
			part.tick();
			if (part.result() == null) {
				return;
			}
			String result = part.result();
			walker.cancel();
			part = null;
			if (there) {
				worked(result);
			} else {
				arrived(result);
			}
			return;
		}
		if (there) {
			if (++looked >= LOOK && (loaded() || looked > LONGEST)) {
				begin();
			}
			return;
		}
		spot = places++ >= MAX_PLACES ? null : abroad.best(item, wanted - gained(), terrain.feet());
		if (spot == null) {
			finish("No more " + item + " anywhere I know of. Gathered " + gained() + ".");
			return;
		}
		if (places > 1 && spot.place().distance(terrain.feet()) > CLOSE_BY && !Recipes.all().getOrDefault(what, java.util.List.of()).isEmpty()) {
			// It may be quicker to make it of something that is to be had here.
			finish("No more " + item + " anywhere near. Gathered " + gained() + ".");
			return;
		}
		Pilot.debug("for " + (wanted - gained()) + " " + item + " to " + spot.source().place() + " at " + spot.pos().toShortString() + ", " + (int) spot.place().distance(terrain.feet()) + " blocks away, about "
				+ (int) spot.cost() + " ticks in all");
		part = WalkTask.over(pilot, spot.pos(), NEAR);
	}

	private void arrived(String result) {
		if (result.startsWith("Done")) {
			there = true;
			looked = 0;
			return;
		}
		Pilot.debug("did not get to " + spot.pos().toShortString() + ": " + result);
		abroad.spend(item, spot.pos());
	}

	private boolean loaded() {
		BlockPos feet = terrain.feet();
		for (int dx = -CHUNKS; dx <= CHUNKS; dx++) {
			for (int dz = -CHUNKS; dz <= CHUNKS; dz++) {
				if (!terrain.loaded(feet.offset(dx * 16, 0, dz * 16))) {
					return false;
				}
			}
		}
		return true;
	}

	/** The way to gather this once it is there. */
	static Task by(Pilot pilot, String item, int count, Sources.Source source) {
		return item.equals("ink_sac") ? new SquidTask(pilot, count) : item.endsWith("_log") && !item.startsWith("stripped") || WoodTask.fungus(item) ? new WoodTask(pilot, item, count) : new DigTask(pilot, item, count, source);
	}

	private void begin() {
		int more = wanted - gained();
		part = by(pilot, item, more, spot.source());
		String problem = part.check();
		if (problem != null) {
			part = null;
			worked(problem);
		}
	}

	private void worked(String result) {
		Pilot.debug("at " + spot.source().place() + ": " + result);
		if (gained() >= wanted) {
			finish("Done: gathered " + gained() + " " + item + ".");
		} else if (result.contains("nventory is full") || result.startsWith(DigTask.WORN)) {
			finish(result);
		} else {
			abroad.spend(item, terrain.feet());
			abroad.spend(item, spot.pos());
			there = false;
		}
	}
}