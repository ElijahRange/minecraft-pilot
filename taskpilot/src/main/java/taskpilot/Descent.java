package taskpilot;

import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.FallingBlock;

/**
 * Finds a way down when everything left is far below. Heals first, because that allows a longer jump. Then looks for any
 * route at all. If there is none and it may, pours sand or gravel over an edge until the stack is high enough to step
 * down onto.
 */
final class Descent {
	private enum Step { HEAL, ROUTE, EDGE, POUR, LOWER }

	private static final int HEAL_LIMIT = 2400;
	private static final int POUR_LIMIT = 1600;
	/** Time for the last block to land. */
	private static final int SETTLE = 50;
	private static final int DEEPEST = 100;
	private static final int ENOUGH_TO_HEAL = 18;

	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final Walker walker;
	private final LocalPlayer player;
	/** Where the stack may stand. */
	private final Predicate<BlockPos> inside;
	private final PathSearch.Goal goal;
	private final boolean mayPour;

	private Step step = Step.HEAL;
	private int ticks;
	private Direction side;
	private BlockPos support;
	/** How many blocks to have left once enough are poured. */
	private int keep;
	private int had;
	private int quiet;

	/** goal: far enough down. */
	Descent(Pilot pilot, Predicate<BlockPos> inside, PathSearch.Goal goal, boolean mayPour) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.walker = pilot.walker;
		this.player = pilot.terrain.player;
		this.inside = inside;
		this.goal = goal;
		this.mayPour = mayPour;
	}

	/** Call every tick. DONE means the player is further down than before, FAILED that there is no way. */
	Hands.Result tick() {
		return switch (step) {
			case HEAL -> heal();
			case ROUTE -> route();
			case EDGE -> edge();
			case POUR -> pour();
			case LOWER -> lower();
		};
	}

	private void next(Step to) {
		Pilot.debug("way down: " + to + " at " + terrain.feet() + ", health " + player.getHealth() + ", may drop " + terrain.maxDrop);
		step = to;
		ticks = 0;
	}

	private Hands.Result heal() {
		boolean heals = player.getFoodData().getFoodLevel() >= ENOUGH_TO_HEAL || bag.count(Bag::food) > 0;
		if (terrain.soft || player.getHealth() >= player.getMaxHealth() || !heals || ++ticks > HEAL_LIMIT) {
			next(Step.ROUTE);
			walker.start(goal, true, null);
		}
		return Hands.Result.BUSY;
	}

	private Hands.Result route() {
		Hands.Result result = walker.tick();
		if (result != Hands.Result.FAILED) {
			return result;
		}
		if (!mayPour || bag.count(Bag::loose) == 0) {
			return Hands.Result.FAILED;
		}
		next(Step.EDGE);
		walker.start(PathSearch.within(pos -> over(pos) != null, terrain.feet()), true, null);
		return Hands.Result.BUSY;
	}

	/** The side of this spot where a stack can be poured, or null. */
	private Direction over(BlockPos feet) {
		if (!terrain.supports(feet.below())) {
			return null;
		}
		for (Direction way : Direction.Plane.HORIZONTAL) {
			BlockPos beside = feet.relative(way);
			if (!inside.test(beside.below()) || !terrain.passable(beside) || !terrain.passable(beside.above())) {
				continue;
			}
			int fall = fall(beside.below());
			if (fall > 0 && fall - terrain.maxDrop <= bag.count(Bag::loose)) {
				return way;
			}
		}
		return null;
	}

	/** How far down it is from beside this space. 0 when it is filled, -1 when it doesn't end on dry, solid ground. */
	private int fall(BlockPos space) {
		for (int depth = 0; depth <= DEEPEST; depth++) {
			BlockPos pos = space.below(depth);
			if (!terrain.passable(pos)) {
				return terrain.floor(pos) ? depth : -1;
			}
		}
		return -1;
	}

	private Hands.Result edge() {
		Hands.Result result = walker.tick();
		if (result != Hands.Result.DONE) {
			return result;
		}
		side = over(terrain.feet());
		if (side == null) {
			return Hands.Result.FAILED;
		}
		support = terrain.feet().below();
		next(Step.POUR);
		plan();
		return Hands.Result.BUSY;
	}

	private void plan() {
		had = bag.count(Bag::loose);
		keep = Math.max(0, had - Math.max(0, fall(support.relative(side)) - Terrain.SAFE_DROP));
		quiet = 0;
	}

	/** Leans over the edge while sneaking, and places blocks against the side of the one underfoot. They fall down. */
	private Hands.Result pour() {
		pilot.controls.sneak = true;
		int left = bag.count(Bag::loose);
		quiet = left == had ? quiet + 1 : 0;
		had = left;
		if (++ticks > POUR_LIMIT) {
			return Hands.Result.FAILED;
		}
		if (left > keep) {
			if (terrain.aimAt(support, side) == null) {
				pilot.controls.forward = Controls.turn(player, side.toYRot(), 30f);
			} else {
				pilot.hands.useOn(support, side, Bag::loose);
			}
			return Hands.Result.BUSY;
		}
		if (quiet < SETTLE) {
			return Hands.Result.BUSY;
		}
		int fall = fall(support.relative(side));
		if (fall < 0 || (fall > terrain.maxDrop && left == 0)) {
			return Hands.Result.FAILED;
		}
		if (fall > Terrain.SAFE_DROP && left > 0) {
			plan();
			return Hands.Result.BUSY;
		}
		next(Step.LOWER);
		walker.start(PathSearch.at(support.relative(side).below(fall - 1)), true, null);
		return Hands.Result.BUSY;
	}

	private Hands.Result lower() {
		Hands.Result result = walker.tick();
		if (result == Hands.Result.DONE) {
			// From here it digs its way down through the stack.
			for (BlockPos pos = terrain.feet().below(); terrain.state(pos).getBlock() instanceof FallingBlock; pos = pos.below()) {
				terrain.placed.add(pos.immutable());
			}
		}
		return result;
	}
}
