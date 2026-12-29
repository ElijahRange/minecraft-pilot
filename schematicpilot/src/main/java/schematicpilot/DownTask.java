package schematicpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * Goes down through its own climbing column, taking it along. Jumping is quicker, but leaves the column standing: then the
 * next climb needs as many blocks again, and in the end every column has to be climbed once more to take it down.
 */
final class DownTask extends Task {
	/** Anything shorter is not worth the walk. */
	private static final int MIN_LENGTH = 8;
	private static final int FAR = 40;
	private static final int LONGEST = 500;
	/** Until the last blocks have dropped and are picked up. */
	private static final int WAIT = 15;
	/** Or a search in vain would go on down to the ground and all over it. */
	private static final int SLACK = 8;
	/** Further below the top than this, and it has fallen past it. */
	private static final int MISSED = 8;
	/** What is in reach right below the feet. One at a time takes twice as long. */
	private static final int AT_ONCE = 4;

	/** Of the column it is on, or on the way to. */
	private BlockPos top;
	/** What it takes out in passing. */
	private final Predicate<BlockPos> along;
	private BlockPos digging;
	/** Those it drops through next, from the lowest up, and the top one of them. */
	private List<BlockPos> under = List.of();
	private BlockPos from;
	private boolean started;
	private final boolean rises;
	/** Has stood on the column. */
	private boolean on;
	private int calm;
	private final Set<BlockPos> stepped = new HashSet<>();

	DownTask(Pilot pilot, BlockPos top, Predicate<BlockPos> along) {
		super(pilot);
		this.top = top;
		this.along = along;
		// Moves along with the top. A column that goes on a step to the side has a new one there. Whoever comes flying from the ground starts below it.
		this.rises = terrain.feet().getY() <= top.getY() - SLACK;
		terrain.bounds = p -> rises && !on || p.getY() > this.top.getY() - SLACK;
	}

	/** How many blocks a column has, and the lowest of them. */
	private record Way(int length, BlockPos foot) { }

	/** The top of the column that is easiest to get onto, or null. way: whether there is a way on from its foot. */
	static BlockPos find(Terrain terrain, Set<BlockPos> not, Predicate<BlockPos> way) {
		BlockPos feet = terrain.feet();
		return terrain.placed.stream().filter(p -> p.getY() < feet.getY() && !not.contains(p)
				&& Math.abs(p.getX() - feet.getX()) + Math.abs(p.getZ() - feet.getZ()) <= FAR && terrain.passable(p.above()) && terrain.headroom(p.above(2)) && good(way(terrain, p), way))
				.min(Comparator.comparingDouble(p -> p.distSqr(feet))).orElse(null);
	}

	/** The same for one it can fly up to, from wherever it is. */
	static BlockPos summit(Terrain terrain, Set<BlockPos> not) {
		BlockPos feet = terrain.feet();
		return terrain.placed.stream().filter(p -> !not.contains(p) && !terrain.placed.contains(p.above()) && column(terrain, p) && terrain.lands(p.above()) && good(way(terrain, p), foot -> true))
				.min(Comparator.comparingDouble(p -> p.distSqr(feet))).orElse(null);
	}

	private static boolean good(Way found, Predicate<BlockPos> way) {
		return found != null && found.length >= MIN_LENGTH && way.test(found.foot);
	}

	/** For the log: what is wrong with each of the columns that stand. */
	static String why(Terrain terrain, Set<BlockPos> not, Predicate<BlockPos> way) {
		return terrain.placed.stream().filter(p -> !terrain.placed.contains(p.above()) && column(terrain, p)).map(p -> p.toShortString() + " length " + (way(terrain, p) == null ? "0" : way(terrain, p).length)
				+ (not.contains(p) ? " tried" : "") + (terrain.passable(p.above()) && terrain.headroom(p.above(2)) ? "" : " covered") + (p.getY() < terrain.feet().getY() ? "" : " higher")
				+ (way(terrain, p) == null || way.test(way(terrain, p).foot) ? "" : " shut in")).collect(java.util.stream.Collectors.joining(", "));
	}

	/** From the top to solid ground, also where the column goes on a step to the side. Null when it ends in mid-air. */
	private static Way way(Terrain terrain, BlockPos top) {
		Set<BlockPos> seen = new HashSet<>();
		BlockPos pos = top;
		while (seen.size() < LONGEST) {
			while (terrain.placed.contains(pos) && terrain.floor(pos)) {
				seen.add(pos);
				pos = pos.below();
			}
			if (terrain.floor(pos) || terrain.groundWithin(pos, Terrain.SAFE_DROP)) {
				return seen.isEmpty() ? null : new Way(seen.size(), pos.above());
			}
			pos = beside(terrain, pos.above(), seen);
			if (pos == null) {
				return null;
			}
		}
		return null;
	}

	/** Where the column goes on next to its lowest block, at most two further down. */
	private static BlockPos beside(Terrain terrain, BlockPos bottom, Set<BlockPos> not) {
		for (int down = 0; down <= 2; down++) {
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos next = bottom.relative(side).below(down);
				if (terrain.placed.contains(next) && terrain.floor(next) && !not.contains(next) && terrain.passable(next.above()) && terrain.headroom(next.above(2))
						&& terrain.passable(bottom.relative(side).above()) && terrain.passable(bottom.relative(side).above(2))) {
					return next;
				}
			}
		}
		return null;
	}

	/** Whether this belongs to a column that is still good for going down. */
	static boolean column(Terrain terrain, BlockPos pos) {
		int count = 1;
		for (BlockPos p = pos.above(); terrain.placed.contains(p); p = p.above()) {
			count++;
		}
		for (BlockPos p = pos.below(); terrain.placed.contains(p); p = p.below()) {
			count++;
		}
		return count >= MIN_LENGTH;
	}

	/** The blocks of the column it can drop through at one go. Only while a fall does no harm. */
	private List<BlockPos> under(BlockPos below) {
		LinkedList<BlockPos> blocks = new LinkedList<>();
		if (terrain.soft && pilot.far.on()) {
			for (BlockPos pos = below; blocks.size() < AT_ONCE && terrain.placed.contains(pos) && pilot.far.can(pos)
					&& (terrain.floor(pos.below()) || terrain.groundWithin(pos, Terrain.SAFE_DROP)); pos = pos.below()) {
				blocks.addFirst(pos);
			}
		}
		return blocks;
	}

	@Override
	String status() {
		return "Climbing down, " + Math.max(0, terrain.feet().getY() - terrain.ground) + " blocks to go";
	}

	@Override
	void tick() {
		under.stream().filter(p -> terrain.placed.contains(p) && terrain.state(p).isAir()).forEach(terrain::gone);
		if (digging != null) {
			if (terrain.passable(digging)) {
				terrain.gone(digging);
				digging = null;
			} else if (!terrain.underfoot(digging)) {
				// Fled, or was pushed. From beside the column it would press against it for ever.
				finish("Was moved off the climbing column.");
			} else if (walker.center(digging, 0.25) && hands.dig(digging) == Hands.Result.FAILED) {
				finish("Could not dig it away.");
			}
			return;
		}
		BlockPos below = terrain.feet().below();
		if (terrain.player.onGround() && below.getX() == top.getX() && below.getZ() == top.getZ() && below.getY() <= top.getY()) {
			started = true;
			on = true;
			walker.cancel();
			// Below the feet there may be something the way down still leads over.
			List<BlockPos> take = new ArrayList<>(terrain.placed.stream().filter(p -> p.getY() >= below.getY() + 1 && !terrain.underfoot(p) && pilot.far.can(p) && along.test(p)).toList());
			if (!below.equals(from)) {
				from = below;
				under = under(below);
			}
			under.stream().filter(p -> !terrain.state(p).isAir() && pilot.far.can(p)).forEach(take::add);
			if (pilot.far.tick(take)) {
				calm = 0;
				return;
			}
			// With those below it gone already, the ground is further away.
			int drop = Terrain.SAFE_DROP + under.size();
			if (terrain.placed.contains(below) && (terrain.floor(below.below()) || terrain.groundWithin(below, drop))) {
				digging = below;
				calm = 0;
			} else if (terrain.placed.contains(below) && beside(terrain, below, stepped) != null) {
				stepped.add(below);
				top = beside(terrain, below, stepped);
				walker.start(PathSearch.at(top.above()), false, null);
			} else if (++calm > WAIT) {
				finish("Done: came down.");
			}
			return;
		}
		if (terrain.player.onGround() && terrain.feet().getY() < top.getY() - MISSED && (on || !rises)) {
			// Down already. Climbing back up only to come down again would be of no use.
			finish("Fell past the climbing column.");
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				finish("Could not get onto the climbing column.");
			}
			return;
		}
		if (!terrain.player.onGround()) {
			return;
		}
		if (started) {
			finish("Did not get onto the climbing column.");
			return;
		}
		started = true;
		walker.start(PathSearch.at(top.above()), true, rises ? null : Bag::scaffold);
	}
}
