package taskpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.phys.Vec3;

/** Which blocks of a layer can go at the same time, and where to stand for the next ones. */
final class Wave {
	/** Plans this much closer than what is in reach, because it never stands exactly in the middle of a block. */
	private static final double SLACK = 0.3;
	private static final int FAR = 6;
	/** How many blocks more it has to get at for one step further. */
	private static final double STEP = 1.5;
	/** On top of the layer, the block underfoot is left over. */
	private static final double ON_TOP = 6;

	private final Terrain terrain;
	private final Walker walker;

	Wave(Terrain terrain, Walker walker) {
		this.terrain = terrain;
		this.walker = walker;
	}

	/**
	 * due: what may go in this layer. steps: how far the blocks over a cave are from firm ground, from the layer itself.
	 * Over a cave a block only goes when nothing further out depends on it any more, and never while walking there.
	 */
	List<BlockPos> inReach(List<BlockPos> due, Map<BlockPos, Integer> steps) {
		List<BlockPos> near = new ArrayList<>();
		if (!steps.isEmpty() && walker.active()) {
			return near;
		}
		int least = steps.getOrDefault(terrain.feet().below(), 0);
		for (BlockPos pos : due) {
			if (terrain.digger.reaches(pos) && terrain.digger.can(pos)) {
				near.add(pos);
			} else {
				least = Math.max(least, steps.getOrDefault(pos, 0));
			}
		}
		int lowest = least;
		near.removeIf(pos -> steps.getOrDefault(pos, 0) < lowest || terrain.underfoot(pos) || walker.needs(pos) || buries(pos));
		Vec3 eye = terrain.player.getEyePosition();
		// The furthest first, so that it can walk on while the last ones are still under way.
		near.sort(Comparator.<BlockPos>comparingInt(pos -> -steps.getOrDefault(pos, 0)).thenComparing(pos -> terrain.liquid(pos.below()))
				.thenComparingDouble(pos -> -Digger.distance(eye, pos)));
		return near;
	}

	/** What lies loose on top would come down on the player. */
	private boolean buries(BlockPos pos) {
		double dx = Math.abs(terrain.player.getX() - pos.getX() - 0.5);
		double dz = Math.abs(terrain.player.getZ() - pos.getZ() - 0.5);
		return pos.getY() > terrain.player.getY() && dx < 1 && dz < 1 && loose(pos.above());
	}

	/** What lies loose on top holds back water or lava, and would come down. */
	boolean floods(BlockPos pos) {
		BlockPos above = pos.above();
		if (!loose(above)) {
			return false;
		}
		for (; loose(above); above = above.above()) {
			for (Direction side : Direction.Plane.HORIZONTAL) {
				if (terrain.liquid(above.relative(side))) {
					return true;
				}
			}
		}
		return terrain.liquid(above);
	}

	private boolean loose(BlockPos pos) {
		return terrain.state(pos).getBlock() instanceof FallingBlock;
	}

	/** Where to stand to get at a block and at as many of the others as possible, or null. low: the floor may be as far down as this. */
	BlockPos spot(BlockPos pos, List<BlockPos> due, int low, Predicate<BlockPos> region) {
		double range = terrain.digger.range() + 0.7 - SLACK;
		BlockPos feet = terrain.feet();
		BlockPos best = null;
		double bestScore = -Double.MAX_VALUE;
		for (BlockPos cell : BlockPos.betweenClosed(pos.offset(-FAR, low - pos.getY(), -FAR), pos.offset(FAR, 1, FAR))) {
			if ((cell.getX() == pos.getX() && cell.getZ() == pos.getZ()) || !region.test(cell) || !terrain.floor(cell.below())
					|| !terrain.passable(cell) || !terrain.passable(cell.above()) || terrain.digger.pending(cell.below())) {
				continue;
			}
			Vec3 eye = PathSearch.eyeAt(cell);
			if (Digger.distance(eye, pos) > range) {
				continue;
			}
			double score = -STEP * Math.sqrt(cell.distSqr(feet)) - (cell.getY() > pos.getY() ? ON_TOP : 0);
			for (BlockPos other : due) {
				score += !terrain.digger.pending(other) && Digger.distance(eye, other) <= range ? 1 : 0;
			}
			if (score > bestScore) {
				bestScore = score;
				best = cell.immutable();
			}
		}
		return best;
	}
}
