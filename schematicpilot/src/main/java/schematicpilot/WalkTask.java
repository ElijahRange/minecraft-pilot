package schematicpilot;

import net.minecraft.core.BlockPos;

/** Walks a long way in short stretches, digging and climbing through natural ground where it has to. */
final class WalkTask extends Task {
	private static final double STRETCH = 28;
	private static final int MAX_FAILURES = 3;
	private static final int DEEP = 5;

	private BlockPos target;
	private final double distance;
	/** Only where on the map counts, whatever the height there. */
	private boolean level;
	private int failures;

	WalkTask(Pilot pilot, BlockPos target, double distance) {
		super(pilot);
		this.target = target;
		this.distance = distance;
	}

	/** To somewhere over the land, on top of whatever is there. */
	static WalkTask over(Pilot pilot, BlockPos target, double distance) {
		WalkTask task = new WalkTask(pilot, target, distance);
		task.level = true;
		return task;
	}

	/** The ground there, once it is in sight. */
	private void ground() {
		if (level && terrain.level.dimensionType().hasCeiling()) {
			// The top of everything is the roof there. What counts is how far it is, whatever the height.
			target = target.atY(terrain.feet().getY());
		} else if (level) {
			target = target.atY(terrain.loaded(target) ? terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, target.getX(), target.getZ()) : terrain.feet().getY());
		}
	}

	/** Coming back from a mine it was close enough while still in the rock below, and from there it found no way up. */
	private boolean under(BlockPos pos) {
		return pos.getY() < target.getY() - DEEP && terrain.covered(pos);
	}

	private BlockPos tried;
	private int hops;
	private static final int MAX_HOPS = 60;
	private static final double WORTH_HOPPING = 36;
	private final java.util.Set<BlockPos> been = new java.util.HashSet<>();

	/** Over lava and through the open space of the Nether, from one place to stand to the next. */
	private boolean caverns() {
		ground();
		if (away() < Math.max(distance, WORTH_HOPPING) || hops >= MAX_HOPS || !pilot.wings.cavern(target, distance, been)) {
			return false;
		}
		hops++;
		return true;
	}

	private int crossings;
	private static final int MAX_CROSSINGS = 4;
	/** A long flight comes down somewhere this close, and the rest goes on foot or from block to block. */
	private static final int LANDING = 32;
	/** From here it found no way up into the open, such as from below the sea. So it goes on down there first, and tries again further on. */
	private BlockPos shut;
	private boolean rising;
	private int blind;
	private static final int MAX_BLIND = 8;
	private static final int FURTHER = 48;
	/** A long way up seldom goes through in one go. As long as it gets this much higher each time, it goes on from there. */
	private static final int RISEN = 4;
	private int from;
	/** Failures only count as long as it gets no closer in between. */
	private static final double CLOSER = 12;
	private double failedAt = Double.POSITIVE_INFINITY;

	/** Over the land in one go, instead of from one stretch to the next. Returns false when it goes on foot. */
	private boolean sails() {
		if (!terrain.level.dimensionType().hasSkyLight()) {
			return caverns();
		}
		if (shut != null) {
			if (shut.closerThan(terrain.feet(), FURTHER)) {
				return false;
			}
			shut = null;
		}
		if (tried != null && !tried.closerThan(terrain.feet(), 64)) {
			// It got on from there, so that try doesn't count.
			crossings = 0;
		}
		tried = terrain.feet();
		double flat = Math.hypot(target.getX() - terrain.feet().getX(), target.getZ() - terrain.feet().getZ());
		if (flat < Wings.LONG || crossings >= MAX_CROSSINGS || !pilot.wings.ready() || !pilot.wings.lasts(flat) || !terrain.level.dimensionType().hasSkyLight()) {
			return false;
		}
		crossings++;
		if (pilot.wings.sky(terrain.feet())) {
			return pilot.wings.voyage(target, (int) Math.max(distance, LANDING));
		}
		rising = true;
		from = terrain.feet().getY();
		walker.start(PathSearch.sky(terrain, pilot.wings::sky), true, Bag::scaffold);
		return true;
	}

	private double away() {
		return Math.sqrt(terrain.feet().distSqr(target));
	}

	@Override
	String status() {
		return (pilot.wings.busy() ? "Flying, " : "Walking, ") + (int) away() + " blocks to go";
	}

	@Override
	void tick() {
		if (walker.active()) {
			Hands.Result result = walker.tick();
			if (result == Hands.Result.FAILED && rising && terrain.feet().getY() >= from + RISEN) {
				Pilot.debug("up to " + terrain.feet().getY() + " so far, from " + from);
				return;
			}
			if (result == Hands.Result.FAILED && !rising) {
				failures = away() < failedAt - CLOSER ? 0 : failures;
				failedAt = away();
			}
			if (result == Hands.Result.FAILED && rising && blind < MAX_BLIND) {
				blind++;
				shut = terrain.feet();
				Pilot.debug("no way out into the open from " + shut.toShortString() + ", goes on down here first");
			} else if (result == Hands.Result.FAILED && ++failures > MAX_FAILURES) {
				finish("I could not find a way there.");
			}
			return;
		}
		rising = false;
		if (sails()) {
			return;
		}
		ground();
		boolean demanding = failures < 2;
		if (away() <= distance + 1 && !(demanding && under(terrain.feet()))) {
			finish("Done: arrived.");
			return;
		}
		// After a failure, a shorter stretch gives more ways round.
		double left = away() - (failures == 0 && shut == null && terrain.level.dimensionType().hasSkyLight() ? walker.stretch(target, STRETCH) : STRETCH / (failures + 1));
		PathSearch.Goal stretch = PathSearch.closer(target, Math.max(distance, left));
		if (demanding && left <= distance) {
			stretch = PathSearch.surfaced(stretch, target, this::under);
		}
		walker.start(pilot.site.test(target) ? stretch : PathSearch.outside(stretch, pilot.site), true, Bag::scaffold);
	}
}