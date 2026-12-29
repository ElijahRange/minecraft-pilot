package schematicpilot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;

/**
 * Takes down climbing blocks that stand high up: straight up from the ground at the one place where most of them are in reach on
 * the way, and down again through its own column, taking them along. Every climb costs time by its height, so few are better than short ones.
 */
final class ClimbTask extends Task {
	private static final int AROUND = 5;
	private static final double EYE = 1.62;
	/** Ticks for one block of height, up and down again. */
	private static final double UP = 16;
	/** What it saves for every block of height that another column is taken down by, because it no longer needs a climb of its own. */
	private static final double SAVED = 6;
	/** One of its own in the way has to be dug out first. */
	private static final double INSIDE = 3;
	private static final int DEEPEST = 320;
	/** Up out of a slope, when what stands there is lower than the ground beside it. */
	private static final int SLOPE = 8;

	/** Where to climb: the place to stand on the ground, and the height of the feet at the top. */
	record Way(BlockPos foot, int top) {
		int height() {
			return top - foot.getY();
		}
	}

	private final Way way;
	private final Predicate<BlockPos> along;
	private DownTask down;
	private boolean climbing;
	private int walks;

	ClimbTask(Pilot pilot, Way way, Predicate<BlockPos> along) {
		super(pilot);
		this.way = way;
		this.along = along;
	}

	/**
	 * The best place for the highest of these that can be had at all, or null. free: whether the build leaves room for a climbing
	 * block there. good: whether the place on the ground can be got to. most: how high it may be.
	 */
	static Way best(Terrain terrain, Collection<BlockPos> high, Set<BlockPos> not, Predicate<BlockPos> free, Predicate<BlockPos> good, int most) {
		Map<BlockPos, Integer> tops = new HashMap<>();
		high.forEach(p -> tops.merge(p.atY(0), p.getY(), Math::max));
		List<Map.Entry<BlockPos, Integer>> columns = new ArrayList<>(tops.entrySet());
		columns.sort(Map.Entry.<BlockPos, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()));
		BlockPos feet = terrain.feet();
		for (int i = 0; i < columns.size(); i++) {
			Map.Entry<BlockPos, Integer> highest = columns.get(i);
			// Those above this one are not to be had from anywhere.
			List<Map.Entry<BlockPos, Integer>> rest = columns.subList(i, columns.size());
			Way best = null;
			double bestWorth = Double.NEGATIVE_INFINITY;
			for (int dx = -AROUND; dx <= AROUND; dx++) {
				for (int dz = -AROUND; dz <= AROUND; dz++) {
					BlockPos at = highest.getKey().offset(dx, 0, dz);
					if (not.contains(at) || beside(at, highest.getKey()) >= FarDig.PLAN_REACH) {
						continue;
					}
					int top = Integer.MIN_VALUE;
					List<Integer> taken = new ArrayList<>();
					for (Map.Entry<BlockPos, Integer> column : rest) {
						double aside = beside(at, column.getKey());
						if (aside < FarDig.PLAN_REACH) {
							top = Math.max(top, (int) Math.ceil(column.getValue() - EYE - Math.sqrt(FarDig.PLAN_REACH * FarDig.PLAN_REACH - aside * aside)));
							taken.add(column.getValue());
						}
					}
					Way found = shaft(terrain, at, top, free);
					if (found == null || found.height() > most || !good.test(found.foot)) {
						continue;
					}
					double worth = -UP * found.height() - Math.sqrt(found.foot.distSqr(feet));
					for (int height : taken) {
						worth += SAVED * Math.max(0, height - found.foot.getY());
					}
					for (int y = found.foot.getY(); y < found.top; y++) {
						worth -= terrain.placed.contains(at.atY(y)) ? INSIDE : 0;
					}
					if (worth > bestWorth) {
						bestWorth = worth;
						best = found;
					}
				}
			}
			if (best != null) {
				return best;
			}
		}
		return null;
	}

	/** From the middle of one column to the side of another. */
	private static double beside(BlockPos at, BlockPos other) {
		double dx = Math.max(0, Math.abs(at.getX() - other.getX()) - 0.5);
		double dz = Math.max(0, Math.abs(at.getZ() - other.getZ()) - 0.5);
		return Math.sqrt(dx * dx + dz * dz);
	}

	/** The way straight up to this height, from solid ground and with nothing in it but its own blocks. */
	private static Way shaft(Terrain terrain, BlockPos at, int top, Predicate<BlockPos> free) {
		BlockPos pos = at.atY(top + 1);
		if (!terrain.loaded(pos)) {
			return null;
		}
		for (int i = 0; i < SLOPE && !(open(terrain, pos, free) && open(terrain, pos.below(), free)); i++) {
			pos = pos.above();
		}
		int head = pos.getY();
		while (open(terrain, pos, free) && head - pos.getY() < DEEPEST) {
			pos = pos.below();
		}
		if (head - pos.getY() < 2 || !terrain.floor(pos) || terrain.placed.contains(pos) || terrain.lid(pos.above())) {
			return null;
		}
		return new Way(pos.above(), Math.max(top, pos.getY() + 1));
	}

	private static boolean open(Terrain terrain, BlockPos pos, Predicate<BlockPos> free) {
		return free.test(pos) && (terrain.placed.contains(pos) ? terrain.state(pos).isAir() || terrain.mayBreak(pos) : terrain.passable(pos) && terrain.yields(pos));
	}

	@Override
	String status() {
		return down != null ? down.status() : climbing ? "Climbing up, " + Math.max(0, way.top - terrain.feet().getY()) + " blocks to go" : "Walking to where I climb";
	}

	@Override
	void tick() {
		if (down != null) {
			down.tick();
			if (down.result() != null) {
				finish(down.result());
			}
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED && climbing) {
				comeDown();
			}
			return;
		}
		if (!terrain.player.onGround() && !terrain.player.isInWater()) {
			return;
		}
		if (climbing) {
			comeDown();
		} else if (terrain.feet().equals(way.foot)) {
			climbing = true;
			// Straight up or not at all. A column that moves sideways cannot be climbed down again.
			terrain.bounds = p -> p.getX() == way.foot.getX() && p.getZ() == way.foot.getZ();
			walker.start(PathSearch.at(way.foot.atY(way.top)), true, Bag::scaffold);
		} else if (++walks == 1) {
			walker.start(PathSearch.at(way.foot), false, null);
		} else if (walks == 2) {
			walker.start(PathSearch.at(way.foot), true, Bag::scaffold);
		} else {
			finish("I found no way to the foot of the climb.");
		}
	}

	private void comeDown() {
		walker.cancel();
		down = new DownTask(pilot, terrain.feet().below(), along);
	}
}
