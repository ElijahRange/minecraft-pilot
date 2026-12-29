package schematicpilot;

import java.util.HashMap;

import net.minecraft.world.item.Item;

/** Puts down a barrel for the stock beside the site and remembers it like a chest the player pointed out. It stays when the build is done. */
final class StoreTask extends Task {
	private static final int LIMIT = 1200;

	private final Project project;
	private final Item item;
	private final Station station;
	private int ticks;

	StoreTask(Pilot pilot, Project project, Item item) {
		super(pilot);
		this.project = project;
		this.item = item;
		this.station = new Station(pilot, p -> false, item);
	}

	@Override
	String status() {
		return "Putting down a " + Rules.name(item) + " for the stock";
	}

	@Override
	boolean usesScreen() {
		return true;
	}

	@Override
	void tick() {
		if (++ticks > LIMIT) {
			finish("I found no place for a " + Rules.name(item) + ".");
			return;
		}
		switch (station.tick()) {
			case FAILED -> finish("I found no place for a " + Rules.name(item) + ".");
			case OPEN -> {
				terrain.player.closeContainer();
				// Not a climbing block, or it would be taken away with those.
				terrain.placed.remove(station.pos);
				project.chests.put(station.pos, new HashMap<>());
				project.crates.put(station.pos, new HashMap<>());
				project.save(pilot.mc);
				finish("Done: put down a " + Rules.name(item) + " at " + station.pos.toShortString() + ".");
			}
			default -> { }
		}
	}
}