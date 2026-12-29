package taskpilot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * The chunks to clear and the order to do them in: the ones furthest from the base first, so there is always ground
 * left to walk over. Columns along a border belong to whichever chunk is cleared last. That leaves a wall standing
 * between a finished pit and the chunks still to do.
 */
final class Area {
	/** How much deeper than its surroundings a chunk has to be to count as half dug. */
	private static final int STARTED_DEPTH = 6;

	record Tile(int x, int z) { }

	private record Look(Tile tile, int state, double distance) { }

	private static final int DONE = 0;
	private static final int STARTED = 1;
	private static final int UNTOUCHED = 2;

	final int minX;
	final int minZ;
	final int size;
	final int countX;
	final int countZ;
	final int bottom;
	private final List<Tile> order = new ArrayList<>();
	private final int[] owner;
	private int done;

	/** size: the width of one chunk. */
	Area(int minX, int minZ, int size, int countX, int countZ, int bottom) {
		this.minX = minX;
		this.minZ = minZ;
		this.size = size;
		this.countX = countX;
		this.countZ = countZ;
		this.bottom = bottom;
		this.owner = new int[size * countX * size * countZ];
	}

	/** The same chunks, looked at afresh. */
	Area again() {
		return new Area(minX, minZ, size, countX, countZ, bottom);
	}

	int maxX() {
		return minX + size * countX - 1;
	}

	int maxZ() {
		return minZ + size * countZ - 1;
	}

	BlockPos middle() {
		return new BlockPos((minX + maxX() + 1) / 2, 64, (minZ + maxZ() + 1) / 2);
	}

	int count() {
		return countX * countZ;
	}

	/** How many chunks were already cleared at the start. They come first in the order. */
	int done() {
		return done;
	}

	Tile tile(int rank) {
		return order.get(rank);
	}

	boolean contains(BlockPos pos) {
		return pos.getX() >= minX && pos.getX() <= maxX() && pos.getZ() >= minZ && pos.getZ() <= maxZ();
	}

	/** The place in the order of the chunk that digs this column, or -1 outside the area. */
	int owner(int x, int z) {
		return x < minX || x > maxX() || z < minZ || z > maxZ() ? -1 : owner[(z - minZ) * size * countX + x - minX];
	}

	/** Whether a chunk later in the order lies in this direction. */
	boolean laterNeighbour(int rank, int dx, int dz) {
		Tile tile = tile(rank);
		return order.indexOf(new Tile(tile.x + dx, tile.z + dz)) > rank;
	}

	/** A column between this chunk and one that is already gone, or something left standing over there. */
	boolean railing(int x, int z, int rank) {
		int here = owner(x, z);
		if (here < 0 || here > rank) {
			return false;
		}
		if (here < rank) {
			return true;
		}
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				int next = owner(x + dx, z + dz);
				if (next >= 0 && next < rank) {
					return true;
				}
			}
		}
		return false;
	}

	/** Parts of the area the game has not loaded can't be looked at. */
	boolean loaded(Terrain terrain) {
		for (int x = minX; x <= maxX(); x += 8) {
			for (int z = minZ; z <= maxZ(); z += 8) {
				if (!terrain.loaded(new BlockPos(x, bottom, z))) {
					return false;
				}
			}
		}
		return terrain.loaded(new BlockPos(maxX(), bottom, maxZ()));
	}

	/** Works out the order from what is there now, so stopping and starting again carries on where it was. */
	void arrange(Terrain terrain, BlockPos home) {
		BlockPos from = home != null ? home : new BlockPos(minX, 64, minZ);
		List<Look> looks = new ArrayList<>();
		for (int x = 0; x < countX; x++) {
			for (int z = 0; z < countZ; z++) {
				double dx = minX + (x + 0.5) * size - from.getX();
				double dz = minZ + (z + 0.5) * size - from.getZ();
				looks.add(new Look(new Tile(x, z), look(terrain, x, z), dx * dx + dz * dz));
			}
		}
		looks.sort(Comparator.comparingInt(Look::state).thenComparing(Comparator.comparingDouble(Look::distance).reversed()));
		order.clear();
		looks.forEach(l -> order.add(l.tile));
		done = (int) looks.stream().filter(l -> l.state == DONE).count();
		int[] ranks = new int[count()];
		for (int i = 0; i < order.size(); i++) {
			ranks[order.get(i).z * countX + order.get(i).x] = i;
		}
		for (int x = 0; x < size * countX; x++) {
			for (int z = 0; z < size * countZ; z++) {
				int last = 0;
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						int nx = Math.clamp(x + dx, 0, size * countX - 1) / size;
						int nz = Math.clamp(z + dz, 0, size * countZ - 1) / size;
						last = Math.max(last, ranks[nz * countX + nx]);
					}
				}
				owner[z * size * countX + x] = last;
			}
		}
	}

	/** Leaves the outermost columns out, because walls may still be standing there. */
	private int look(Terrain terrain, int tileX, int tileZ) {
		int x1 = minX + tileX * size + 1;
		int z1 = minZ + tileZ * size + 1;
		int inner = size - 2;
		int[] heights = new int[inner * inner];
		int top = bottom;
		int left = 0;
		for (int x = 0; x < inner; x++) {
			for (int z = 0; z < inner; z++) {
				int height = terrain.level.getHeight(Heightmap.Types.WORLD_SURFACE, x1 + x, z1 + z);
				heights[x * inner + z] = terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x1 + x, z1 + z);
				top = Math.max(top, height);
				for (int y = bottom; y < height; y++) {
					BlockPos pos = new BlockPos(x1 + x, y, z1 + z);
					BlockState state = terrain.state(pos);
					if (!state.isAir() && !state.hasBlockEntity() && state.getDestroySpeed(terrain.level, pos) >= 0) {
						left++;
					}
				}
			}
		}
		if (left == 0 || left * 50L < (long) inner * inner * (top - bottom)) {
			return DONE;
		}
		int[] around = new int[size * 4];
		for (int i = 0; i < size; i++) {
			around[i * 4] = height(terrain, x1 - 3, z1 - 1 + i);
			around[i * 4 + 1] = height(terrain, x1 + inner + 2, z1 - 1 + i);
			around[i * 4 + 2] = height(terrain, x1 - 1 + i, z1 - 3);
			around[i * 4 + 3] = height(terrain, x1 - 1 + i, z1 + inner + 2);
		}
		Arrays.sort(heights);
		Arrays.sort(around);
		return around[around.length / 2] - heights[heights.length / 2] > STARTED_DEPTH ? STARTED : UNTOUCHED;
	}

	private static int height(Terrain terrain, int x, int z) {
		return terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
	}
}
