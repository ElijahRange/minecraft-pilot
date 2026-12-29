package taskpilot;

import java.util.Arrays;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.levelgen.Heightmap;

/** A bed, and maybe chests, down in the wall of the pit or in the ground right beside it, instead of up at the surface. */
final class Deep {
	/** Further from the area than this are only dungeons and villages. */
	private static final int NEAR = 6;
	private static final int AROUND = 8;
	private static final int AROUND_Y = 5;
	/** Less than this below the ground around it is a house on a slope. */
	private static final int BELOW_GROUND = 6;
	/** Costs of a route that stacks blocks to get up, and of one that digs straight down. */
	private static final double UP = 22;
	private static final double DOWN = 45;

	private Deep() {
	}

	/** The bed beside the area that is closest to the player, at any depth, or null. */
	static BlockPos bed(Terrain terrain, Area area) {
		BlockPos from = terrain.player.blockPosition();
		BlockPos best = null;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int x = area.minX - NEAR; x <= area.maxX() + NEAR; x++) {
			for (int z = area.minZ - NEAR; z <= area.maxZ() + NEAR; z++) {
				if (area.contains(pos.set(x, 0, z))) {
					continue;
				}
				int top = terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
				for (int y = area.bottom; y <= top; y++) {
					if (terrain.state(pos.set(x, y, z)).is(BlockTags.BEDS) && (best == null || pos.distSqr(from) < best.distSqr(from))) {
						best = pos.immutable();
					}
				}
			}
		}
		return best;
	}

	/** Whether this is well below the ground around it, and so close to the area that the pit is the way there. */
	static boolean is(Terrain terrain, Area area, BlockPos pos) {
		if (pos.getX() < area.minX - AROUND || pos.getX() > area.maxX() + AROUND || pos.getZ() < area.minZ - AROUND || pos.getZ() > area.maxZ() + AROUND) {
			return false;
		}
		int[] ground = BlockPos.betweenClosedStream(pos.offset(-NEAR, 0, -NEAR), pos.offset(NEAR, 0, NEAR)).filter(p -> !area.contains(p))
				.mapToInt(p -> height(terrain, p.getX(), p.getZ())).toArray();
		return ground.length > 0 && pos.getY() < middle(ground) - BELOW_GROUND;
	}

	private static int height(Terrain terrain, int x, int z) {
		return terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
	}

	private static int middle(int[] heights) {
		Arrays.sort(heights);
		return heights[heights.length / 2];
	}

	/** The height of the floor of a pit. What still stands in it, such as stairs, doesn't count. */
	static int floor(Terrain terrain, int minX, int minZ, int maxX, int maxZ) {
		return middle(BlockPos.betweenClosedStream(minX, 0, minZ, maxX, 0, maxZ).mapToInt(p -> height(terrain, p.getX(), p.getZ())).toArray());
	}

	/** Right at it, not somewhere above or below. */
	static boolean at(BlockPos pos, BlockPos middle) {
		return PathSearch.flat(pos, middle) <= AROUND && Math.abs(pos.getY() - middle.getY()) <= AROUND_Y;
	}

	/**
	 * Whether the game still finds a place for the player at this bed once everything in the area is gone: a floor beside
	 * the bed, or room to stand on the bed itself.
	 */
	static boolean lasts(Terrain terrain, Area area, BlockPos bed) {
		BlockState state = terrain.state(bed);
		if (!(state.getBlock() instanceof BedBlock)) {
			return true;
		}
		Direction facing = state.getValue(BedBlock.FACING);
		BlockPos other = bed.relative(state.getValue(BedBlock.PART) == BedPart.HEAD ? facing.getOpposite() : facing);
		for (BlockPos part : new BlockPos[] {bed, other}) {
			if (terrain.passable(part.above()) && terrain.passable(part.above(2))) {
				return true;
			}
			for (BlockPos beside : BlockPos.betweenClosed(part.offset(-1, 0, -1), part.offset(1, 0, 1))) {
				if (!area.contains(beside) && terrain.passable(beside) && terrain.passable(beside.above()) && terrain.floor(beside.below())) {
					return true;
				}
			}
		}
		return false;
	}

	/** The same goal for a route that has to climb or dig most of the way to this height. Heading straight there keeps the search short. */
	static PathSearch.Goal steep(PathSearch.Goal goal, int y) {
		return new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return goal.reached(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				int up = y - pos.getY();
				return goal.estimate(pos.atY(y)) + (up > 0 ? UP * up : -DOWN * up);
			}
		};
	}
}
