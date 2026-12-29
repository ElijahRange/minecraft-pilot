package taskpilot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * A spiral staircase left standing inside the pit, one block in from the edge. The landing is level with the ground
 * outside, and each step after it is one lower. Only for pits begun by an older version: new ones get a Passage.
 */
final class Stairs {
	/** Fewer steps than this in a row could just as well be uneven ground. */
	private static final int STANDING = 5;

	final BlockPos landing;
	private final List<BlockPos> ring;
	private final int bottom;

	private Stairs(BlockPos landing, List<BlockPos> ring, int bottom) {
		this.landing = landing;
		this.ring = ring;
		this.bottom = bottom;
	}

	/**
	 * Finds the stairs that are there from an earlier start, wherever they lead out, or null when there are none. With
	 * several that could be meant, the one closest to where the player wants to get out. pit: columns that are being dug
	 * too, so the way out can't lead there.
	 */
	static Stairs plan(Terrain terrain, int minX, int minZ, int maxX, int maxZ, int bottom, BlockPos exitNear, Predicate<BlockPos> pit) {
		BlockPos bestLanding = null;
		Direction bestOut = null;
		double bestScore = Double.MAX_VALUE;
		int mostStanding = STANDING - 1;
		List<BlockPos> ring = ring(minX + 1, minZ + 1, maxX - 1, maxZ - 1);
		for (Direction out : Direction.Plane.HORIZONTAL) {
			int length = out.getAxis() == Direction.Axis.X ? maxZ - minZ : maxX - minX;
			for (int i = 1; i < length; i++) {
				BlockPos edge = switch (out) {
					case NORTH -> new BlockPos(minX + i, 0, minZ);
					case SOUTH -> new BlockPos(minX + i, 0, maxZ);
					case WEST -> new BlockPos(minX, 0, minZ + i);
					default -> new BlockPos(maxX, 0, minZ + i);
				};
				BlockPos outside = edge.relative(out);
				if (pit.test(outside)) {
					continue;
				}
				int y = terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, outside.getX(), outside.getZ()) - 1;
				BlockPos ground = outside.atY(y);
				if (y <= bottom || !terrain.floor(ground) || !terrain.passable(ground.above()) || !terrain.passable(ground.above(2))) {
					continue;
				}
				double score = exitNear == null ? 0 : Math.sqrt(ground.distSqr(exitNear));
				int first = ring.indexOf(edge.relative(out.getOpposite()));
				// The ground outside may have been built on or dug into since.
				for (int top = y + 1; top >= y - 1; top--) {
					int standing = standing(terrain, ring, first, top, bottom);
					if (standing > mostStanding || (standing == mostStanding && bestLanding != null && score < bestScore)) {
						mostStanding = standing;
						bestScore = score;
						bestLanding = edge.atY(top);
						bestOut = out;
					}
				}
			}
		}
		if (bestLanding == null) {
			return null;
		}
		Pilot.debug("using the stairs that are there: " + mostStanding + " steps, landing " + bestLanding);
		BlockPos first = bestLanding.relative(bestOut.getOpposite()).atY(0);
		Collections.rotate(ring, -ring.indexOf(first));
		return new Stairs(bestLanding, ring, bottom);
	}

	/** How many steps of the stairs from this landing can be walked on already. */
	private static int standing(Terrain terrain, List<BlockPos> ring, int first, int landing, int bottom) {
		int found = 0;
		for (int y = landing - 1; y >= bottom; y--) {
			BlockPos step = ring.get((first + landing - 1 - y) % ring.size()).atY(y);
			// With air below it, or below the block it was built up on, it is certainly a step and not the floor.
			boolean hangs = terrain.passable(step.below()) || terrain.passable(step.below(2));
			found += hangs && terrain.floor(step) && terrain.passable(step.above()) && terrain.passable(step.above(2)) ? 1 : 0;
		}
		return found;
	}

	private static List<BlockPos> ring(int x1, int z1, int x2, int z2) {
		List<BlockPos> ring = new ArrayList<>();
		for (int x = x1; x < x2; x++) {
			ring.add(new BlockPos(x, 0, z1));
		}
		for (int z = z1; z < z2; z++) {
			ring.add(new BlockPos(x2, 0, z));
		}
		for (int x = x2; x > x1; x--) {
			ring.add(new BlockPos(x, 0, z2));
		}
		for (int z = z2; z > z1; z--) {
			ring.add(new BlockPos(x1, 0, z));
		}
		return ring;
	}

	/** The step at this height, or null when there is none. */
	BlockPos stepAt(int y) {
		if (y == landing.getY()) {
			return landing;
		}
		int k = landing.getY() - 1 - y;
		return k < 0 || y < bottom ? null : ring.get(k % ring.size()).atY(y);
	}

	boolean contains(BlockPos pos) {
		return pos.equals(stepAt(pos.getY()));
	}
}
