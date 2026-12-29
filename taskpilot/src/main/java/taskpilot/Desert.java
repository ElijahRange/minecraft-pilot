package taskpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Which sand may go. Only the top block of a column under the open sky, and only where nothing beside it is higher. So nothing
 * ever comes down on anybody, and what is left has a slope that can be walked up on every side.
 */
final class Desert {
	/** Works through the land in squares of this size, so that what has dropped is close together. */
	static int SIDE = 32;
	private static final int MARGIN = 4;
	/** So far it stays away from these. What drops beside a cactus is gone as soon as it touches it. */
	private static final int FROM_BUILT = 4;
	private static final int FROM_LAVA = 4;
	private static final int FROM_CACTUS = 2;
	private static final int FROM_WATER = 2;
	/** Where it looks for something built, below and above the ground. */
	private static final int LOOK_DOWN = 10;
	private static final int LOOK_UP = 2;
	/** Thicker than this and there is no need to know what lies below. */
	private static final int THICK = 40;
	/** At the edge of a deeper drop the sand stays, as a railing for the player and for what drops. */
	private static final int CLIFF = 4;
	/** A square with sand in fewer of its columns than this isn't worth the way. Counted in every fourth of them. */
	private static final int SAMPLES = 20;
	private static final int BOX_FROM_CACTUS = 2;
	/** Also built, besides what mining keeps away from. */
	private static final Set<String> ALSO_BUILT = Set.of("hay_block", "tnt", "composter", "cauldron", "water_cauldron", "cobblestone", "mossy_cobblestone", "scaffolding");

	/** A square of land, by its lowest corner. */
	record Square(int x, int z) {
		double distance(BlockPos pos) {
			return Math.hypot(x + SIDE / 2.0 - pos.getX(), z + SIDE / 2.0 - pos.getZ());
		}
	}

	/** The same, with the columns in it that have to stay as they are. */
	record Patch(Square square, boolean[] kept) { }

	private final Terrain terrain;
	private final Map<Block, Boolean> built = new IdentityHashMap<>();
	/** Columns it has dug out itself. Beside those no sand has to stay as a railing. */
	private final Set<Long> open = new HashSet<>();

	Desert(Terrain terrain) {
		this.terrain = terrain;
	}

	static boolean sand(BlockState state) {
		return state.is(Blocks.SAND);
	}

	/** Height of the highest block of a column that is in the way or liquid. */
	int top(int x, int z) {
		return terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1;
	}

	private static boolean loose(BlockState state) {
		return state.getBlock() instanceof FallingBlock;
	}

	/** Loose ground from here down with nothing solid below it. It hangs over a cave, and comes down as soon as something beside it goes. */
	private boolean hollow(int x, int y, int z) {
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, y, z);
		if (!loose(terrain.state(pos))) {
			return false;
		}
		for (int i = 1; i <= THICK; i++) {
			pos.setY(y - i);
			if (!loose(terrain.state(pos))) {
				return !terrain.floor(pos);
			}
		}
		return false;
	}

	/** Under the open sky on ground that holds, and not right beside a cactus. */
	boolean stands(BlockPos feet) {
		int top = top(feet.getX(), feet.getZ());
		if (feet.getY() <= top || (feet.getY() == top + 1 && hollow(feet.getX(), top, feet.getZ()))) {
			return false;
		}
		return !besideCactus(feet);
	}

	private boolean besideCactus(BlockPos feet) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos beside = feet.relative(side);
			if (terrain.state(beside).is(Blocks.CACTUS) || terrain.state(beside.above()).is(Blocks.CACTUS)) {
				return true;
			}
		}
		return false;
	}

	/** Can be stood on here once everything above is gone. */
	boolean bears(BlockPos feet) {
		return terrain.floor(feet.below()) && !hollow(feet.getX(), feet.getY() - 1, feet.getZ()) && !besideCactus(feet);
	}

	/** The same for a route. That also asks about the block it would climb onto, and what counts then is the place on top of it. */
	boolean walks(BlockPos pos) {
		return stands(pos.getY() == top(pos.getX(), pos.getZ()) ? pos.above() : pos);
	}

	/** Digging this out would bring down the sand beside it, or is the sand that hangs there itself. */
	boolean holds(BlockPos pos) {
		if (hollow(pos.getX(), pos.getY(), pos.getZ())) {
			return true;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (hollow(pos.getX() + side.getStepX(), pos.getY(), pos.getZ() + side.getStepZ())) {
				return true;
			}
		}
		return false;
	}

	/** A shulker box is safe here: nothing above it, nothing beside it that would destroy it as an item. */
	boolean safe(BlockPos pos) {
		if (!stands(pos) || terrain.besideLava(pos) || terrain.risky(pos)) {
			return false;
		}
		for (BlockPos near : BlockPos.betweenClosed(pos.offset(-BOX_FROM_CACTUS, -1, -BOX_FROM_CACTUS), pos.offset(BOX_FROM_CACTUS, 1, BOX_FROM_CACTUS))) {
			if (terrain.state(near).is(Blocks.CACTUS)) {
				return false;
			}
		}
		return true;
	}

	/** Things can be thrown this way and fetched again. */
	boolean clear(BlockPos feet, int dx, int dz, int far) {
		for (int i = 1; i <= far; i++) {
			int x = feet.getX() + i * dx;
			int z = feet.getZ() + i * dz;
			int top = top(x, z);
			BlockState state = terrain.state(new BlockPos(x, top, z));
			if (Math.abs(top + 1 - feet.getY()) > Terrain.SAFE_DROP || state.is(Blocks.CACTUS) || !state.getFluidState().isEmpty()) {
				return false;
			}
		}
		return true;
	}

	// ---- Where to go next ----

	private static int corner(int at, int origin) {
		return origin + Math.floorDiv(at - origin, SIDE) * SIDE;
	}

	/** The squares around that have sand on top, the best first: close to the player, and not further away from the start than need be. */
	List<Square> around(BlockPos from, BlockPos start, int radius) {
		List<Square> found = new ArrayList<>();
		// The start is right beside a corner of the first one, so it can begin there.
		int left = start.getX() + 1;
		int back = start.getZ();
		for (int x = corner(from.getX() - radius, left); x <= from.getX() + radius; x += SIDE) {
			for (int z = corner(from.getZ() - radius, back); z <= from.getZ() + radius; z += SIDE) {
				Square square = new Square(x, z);
				if (loaded(square) && sandy(square)) {
					found.add(square);
				}
			}
		}
		found.sort(Comparator.comparingDouble(square -> square.distance(from) + square.distance(start) / 2));
		return found;
	}

	private boolean loaded(Square square) {
		for (int dx : new int[] {-MARGIN, SIDE + MARGIN}) {
			for (int dz : new int[] {-MARGIN, SIDE + MARGIN}) {
				if (!terrain.loaded(new BlockPos(square.x + dx, terrain.player.getBlockY(), square.z + dz))) {
					return false;
				}
			}
		}
		return true;
	}

	private boolean sandy(Square square) {
		int samples = 0;
		for (int x = square.x; x < square.x + SIDE; x += 2) {
			for (int z = square.z; z < square.z + SIDE; z += 2) {
				samples += sand(terrain.state(new BlockPos(x, top(x, z), z))) ? 1 : 0;
			}
		}
		return samples >= SAMPLES;
	}

	private boolean built(BlockPos pos, BlockState state) {
		return !state.isAir() && (state.hasBlockEntity() || built.computeIfAbsent(state.getBlock(), block -> {
			String id = Terrain.id(state);
			return Keepout.built(state) || ALSO_BUILT.contains(id) || id.endsWith("_terracotta");
		})) && !terrain.placed.contains(pos) && !pos.equals(terrain.box);
	}

	/** Has a close look at a square: villages, wells and temples, cacti and pools. */
	Patch look(Square square) {
		boolean[] kept = new boolean[SIDE * SIDE];
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int x = square.x - MARGIN; x < square.x + SIDE + MARGIN; x++) {
			for (int z = square.z - MARGIN; z < square.z + SIDE + MARGIN; z++) {
				int top = top(x, z);
				BlockState state = terrain.state(pos.set(x, top, z));
				int away = state.is(Blocks.CACTUS) ? FROM_CACTUS : terrain.lava(pos) ? FROM_LAVA : !state.getFluidState().isEmpty() ? FROM_WATER : -1;
				for (int y = top + LOOK_UP; y >= top - LOOK_DOWN && away < FROM_BUILT; y--) {
					away = built(pos.set(x, y, z), terrain.state(pos)) ? FROM_BUILT : away;
				}
				for (int kx = Math.max(square.x, x - away); kx <= Math.min(square.x + SIDE - 1, x + away); kx++) {
					for (int kz = Math.max(square.z, z - away); kz <= Math.min(square.z + SIDE - 1, z + away); kz++) {
						kept[(kx - square.x) * SIDE + kz - square.z] = true;
					}
				}
			}
		}
		return new Patch(square, kept);
	}

	/** How high each column is, by the block on top, and how far down it may go. */
	record Depths(int[] top, int[] low) { }

	/**
	 * Inside the patch what stays has a slope that can be walked up on every side, as when what is due is taken over and over. But here
	 * each column can go at once, from the top down, so nothing ever comes down either. At the edge of the patch it stays as a wall, and
	 * the patch beside it takes that away. most: no deeper than this.
	 */
	Depths depths(Patch patch, int most) {
		int[] top = new int[SIDE * SIDE];
		int[] low = new int[SIDE * SIDE];
		for (int i = 0; i < top.length; i++) {
			int x = patch.square.x + i / SIDE;
			int z = patch.square.z + i % SIDE;
			top[i] = top(x, z);
			low[i] = top[i];
			while (!patch.kept[i] && !railing(x, z, top[i]) && low[i] > top[i] - most && sand(terrain.state(new BlockPos(x, low[i], z))) && terrain.mayBreak(new BlockPos(x, low[i], z))) {
				low[i]--;
			}
		}
		for (int i = 0; i < low.length; i++) {
			low[i] = Math.max(low[i], Math.max(i >= SIDE ? low[i - SIDE] - 1 : low[i], i % SIDE > 0 ? low[i - 1] - 1 : low[i]));
		}
		for (int i = low.length - 1; i >= 0; i--) {
			low[i] = Math.max(low[i], Math.max(i < low.length - SIDE ? low[i + SIDE] - 1 : low[i], i % SIDE < SIDE - 1 ? low[i + 1] - 1 : low[i]));
		}
		for (int i = 0; i < low.length; i++) {
			low[i] = Math.min(low[i], top[i]);
			if (low[i] < top[i]) {
				open.add(column(patch.square.x + i / SIDE, patch.square.z + i % SIDE));
			}
		}
		return new Depths(top, low);
	}

	private static long column(int x, int z) {
		return BlockPos.asLong(x, 0, z);
	}

	/** At the edge of a deep drop that it has not dug itself. */
	private boolean railing(int x, int z, int y) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int nx = x + side.getStepX();
			int nz = z + side.getStepZ();
			if (top(nx, nz) < y - CLIFF && !open.contains(column(nx, nz))) {
				return true;
			}
		}
		return false;
	}

	/** All sand of this patch that may go right now, one block of a column after the other. For digging with the attack key. */
	List<BlockPos> due(Patch patch, Predicate<BlockPos> not) {
		List<BlockPos> due = new ArrayList<>();
		for (int i = 0; i < patch.kept.length; i++) {
			if (!patch.kept[i]) {
				BlockPos pos = due(patch.square.x + i / SIDE, patch.square.z + i % SIDE);
				if (pos != null && !not.test(pos)) {
					due.add(pos);
				}
			}
		}
		return due;
	}

	private BlockPos due(int x, int z) {
		int y = top(x, z);
		BlockPos pos = new BlockPos(x, y, z);
		if (!sand(terrain.state(pos))) {
			return null;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int nx = x + side.getStepX();
			int nz = z + side.getStepZ();
			int beside = top(nx, nz);
			if (beside > y || beside < y - CLIFF || beside == y && hollow(nx, y, nz)) {
				return null;
			}
		}
		return hollow(x, y, z) || !terrain.mayBreak(pos) ? null : pos;
	}
}
