package taskpilot;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Finds the best place for the staircase beside the pit: the one that takes the least work from here on. What was dug
 * before costs nothing, so a staircase that is already there wins by itself and nothing has to be remembered.
 */
final class Survey {
	/** Columns of rock left between the pit and the staircase. A blast in the pit can take the first one. */
	private static final int NEAREST = 2;
	private static final int FURTHEST = 8;
	/** The rock, the staircase, the rock behind it, and one more for buildings right behind that. */
	private static final int MARGIN = FURTHEST + 4;

	private static final int FREE = 0;
	private static final int ROCK = 1;
	private static final int LOOSE = 2;
	private static final int WET = 3;
	private static final int HARD = 4;
	private static final int KIND = 7;
	/** Can be stood on. */
	private static final int FLOOR = 8;
	/** Part of something built, or right beside it. */
	private static final int OFF = 16;

	// Roughly in ticks.
	private static final int DIG = 10;
	private static final int DIG_BY_HAND = 110;
	private static final int DIG_LOOSE = 30;
	private static final int PUT_WALL = 15;
	private static final int PUT_STEP = 30;
	/** For each level it gets up by stacking blocks and not by the staircase. */
	private static final int STACK = 35;
	private static final int STAIRS_WANTED = 400;
	private static final int NO_BLOCKS = 400;
	private static final int BLOCK_AWAY = 10;
	private static final int THICKER = 60;
	private static final int GOES_LATER = 200;

	/** Natural blocks the mod otherwise leaves alone, and that are in nobody's way here. */
	private static final Set<String> EXTRA = Set.of("raw_iron_block", "raw_copper_block", "sculk", "sulfur", "cinnabar", "amethyst_block", "packed_ice");

	/**
	 * well: where. top: the step to leave from. low: the lowest step that can be used. lip: up to here there is ground all
	 * around. digs, holes: blocks to dig and to place between low and top.
	 */
	record Place(Well well, int top, int low, int lip, int digs, int holes, double cost) { }

	private final Terrain terrain;
	private final AreaTask home;
	private final int rank;
	private final int dig;
	private final int missing;
	private final int minX;
	private final int minZ;
	private final int maxX;
	private final int maxZ;
	private final int x0;
	private final int z0;
	private final int wide;
	private final int deep;
	private final int[] ground;
	private final Map<BlockState, Integer> kinds = new IdentityHashMap<>();
	private int bottom;
	private int high;
	private byte[] blocks;

	/** rank: which chunk of the area is being dug. */
	Survey(Terrain terrain, AreaTask home, int rank) {
		this(terrain, home, rank, true);
	}

	/** toTheEnd: the staircase should lead all the way down, and not start where that is the least work. */
	Survey(Terrain terrain, AreaTask home, int rank, boolean toTheEnd) {
		boolean tools = home.bag.pickaxeUses() > 0;
		this.dig = tools ? DIG : DIG_BY_HAND;
		this.missing = toTheEnd && tools ? STAIRS_WANTED : STACK;
		this.terrain = terrain;
		this.home = home;
		this.rank = rank;
		Area area = home.area;
		Area.Tile tile = area.tile(rank);
		minX = area.minX + tile.x() * area.size;
		minZ = area.minZ + tile.z() * area.size;
		maxX = minX + area.size - 1;
		maxZ = minZ + area.size - 1;
		x0 = minX - MARGIN;
		z0 = minZ - MARGIN;
		wide = area.size + 2 * MARGIN;
		deep = area.size + 2 * MARGIN;
		ground = new int[wide * deep];
	}

	static boolean diggable(Terrain terrain, BlockState state) {
		return terrain.natural(state) || Bag.scaffold(Terrain.id(state)) || EXTRA.contains(Terrain.id(state));
	}

	/** This chunk or one before it digs this column. */
	private boolean dug(int x, int z) {
		int owner = home.area.owner(x, z);
		return owner >= 0 && owner <= rank;
	}

	/** The usual height of the top block just outside the pit. */
	int rim() {
		int[] heights = new int[8 * home.area.size];
		int found = 0;
		for (int i = 0; i < home.area.size; i++) {
			for (int out = 1; out <= 2; out++) {
				for (int[] at : new int[][] {{minX + i, minZ - out}, {minX + i, maxZ + out}, {minX - out, minZ + i}, {maxX + out, minZ + i}}) {
					if (!dug(at[0], at[1])) {
						heights[found++] = top(at[0], at[1]);
					}
				}
			}
		}
		if (found == 0) {
			return home.exit().getY() - 1;
		}
		java.util.Arrays.sort(heights, 0, found);
		return heights[found / 2];
	}

	private int top(int x, int z) {
		return terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
	}

	/** Reads every block around the pit once, from a height upwards. */
	private void read(int from) {
		int highest = from;
		for (int x = 0; x < wide; x++) {
			for (int z = 0; z < deep; z++) {
				ground[x * deep + z] = top(x0 + x, z0 + z);
				if (!dug(x0 + x, z0 + z)) {
					highest = Math.max(highest, ground[x * deep + z]);
				}
			}
		}
		bottom = from - 1;
		high = highest + Well.ROOM + 2 - bottom;
		blocks = new byte[wide * deep * high];
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int x = 0; x < wide; x++) {
			for (int z = 0; z < deep; z++) {
				if (dug(x0 + x, z0 + z)) {
					continue;
				}
				boolean loaded = terrain.loaded(pos.set(x0 + x, bottom, z0 + z));
				for (int y = 0; y < high; y++) {
					pos.set(x0 + x, bottom + y, z0 + z);
					int kind = loaded ? kind(pos) : HARD;
					blocks[(x * deep + z) * high + y] |= (byte) (kind & (KIND | FLOOR));
					if ((kind & OFF) != 0) {
						off(x - 1, y - 1, z - 1, x + 1, y + 1, z + 1);
					}
				}
			}
		}
		for (BlockPos thing : home.furniture()) {
			off(thing.getX() - x0 - 2, thing.getY() - bottom - 3, thing.getZ() - z0 - 2, thing.getX() - x0 + 2, thing.getY() - bottom + 4, thing.getZ() - z0 + 2);
		}
	}

	private int kind(BlockPos pos) {
		BlockState state = terrain.state(pos);
		int kind = kinds.computeIfAbsent(state, s -> {
			int found;
			if (!s.getFluidState().isEmpty()) {
				found = WET;
			} else if (terrain.passable(pos)) {
				found = FREE;
			} else if (s.hasBlockEntity() || s.getDestroySpeed(terrain.level, pos) < 0 || !diggable(terrain, s)) {
				found = HARD;
			} else {
				found = s.getBlock() instanceof FallingBlock || s.getBlock() instanceof LeavesBlock ? LOOSE : ROCK;
			}
			return found | (terrain.floor(pos) ? FLOOR : 0) | (Keepout.built(s) ? OFF : 0);
		});
		return AreaTask.dressed(state, pos) ? kind | OFF : kind;
	}

	private void off(int x1, int y1, int z1, int x2, int y2, int z2) {
		for (int x = Math.max(0, x1); x <= Math.min(wide - 1, x2); x++) {
			for (int z = Math.max(0, z1); z <= Math.min(deep - 1, z2); z++) {
				for (int y = Math.max(0, y1); y <= Math.min(high - 1, y2); y++) {
					blocks[(x * deep + z) * high + y] |= OFF;
				}
			}
		}
	}

	private int at(int x, int y, int z) {
		return blocks[((x - x0) * deep + z - z0) * high + y - bottom];
	}

	/**
	 * The place that is cheapest to finish between two heights, or null. from: the step it has to reach down to. level: how
	 * high the player's feet have to get, unless the ground is lower. carried: blocks there are to fill gaps with.
	 */
	Place best(int from, int level, int carried, Set<Well> skip) {
		long began = System.nanoTime();
		read(from);
		Place best = null;
		int looked = 0;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			boolean alongX = side.getAxis() == Direction.Axis.Z;
			for (int row = alongX ? minX : minZ; row < (alongX ? maxX : maxZ); row++) {
				int in = edge(side, row);
				int next = edge(side, row + 1);
				if (in < 0 || next < 0) {
					continue;
				}
				for (int rock = NEAREST; rock <= FURTHEST; rock++) {
					int out = rock + 1 - Math.min(in, next);
					Well well = switch (side) {
						case NORTH -> new Well(row, minZ - out - 1);
						case SOUTH -> new Well(row, maxZ + out);
						case WEST -> new Well(minX - out - 1, row);
						default -> new Well(maxX + out, row);
					};
					if (skip.contains(well) || !apart(well)) {
						continue;
					}
					looked++;
					Place place = look(well, from, level, carried, THICKER * (rock - NEAREST));
					if (place != null && (best == null || place.cost < best.cost)) {
						best = place;
					}
				}
			}
		}
		long took = (System.nanoTime() - began) / 1000;
		Pilot.debug("looked at " + looked + " places in " + took + " us, from " + from + ": " + best);
		return best;
	}

	/** One particular place, or null when it can't be used at all. */
	Place only(Well well, int from, int level, int carried) {
		if (well.x() < x0 + 1 || well.z() < z0 + 1 || well.x() + 2 >= x0 + wide || well.z() + 2 >= z0 + deep) {
			return null;
		}
		read(from);
		return look(well, from, level, carried, 0);
	}

	/** How many columns inside the chunk's own border the last dug one of a row is, or -1. Those before it belong to a later chunk. */
	private int edge(Direction side, int row) {
		for (int in = 0; in <= 2; in++) {
			int x = side == Direction.EAST ? maxX - in : side == Direction.WEST ? minX + in : row;
			int z = side == Direction.SOUTH ? maxZ - in : side == Direction.NORTH ? minZ + in : row;
			if (dug(x, z)) {
				return in;
			}
		}
		return -1;
	}

	/** Not in a column that is dug, or too close to one. */
	private boolean apart(Well well) {
		for (int x = well.x() - NEAREST; x <= well.x() + 1 + NEAREST; x++) {
			for (int z = well.z() - NEAREST; z <= well.z() + 1 + NEAREST; z++) {
				if (dug(x, z)) {
					return false;
				}
			}
		}
		return true;
	}

	private Place look(Well well, int from, int level, int carried, double extra) {
		// Only from around it: its own top may have been left open.
		int lip = Integer.MAX_VALUE;
		for (int x = well.x() - 1; x <= well.x() + 2; x++) {
			for (int z = well.z() - 1; z <= well.z() + 2; z++) {
				boolean across = x < well.x() || x > well.x() + 1;
				boolean along = z < well.z() || z > well.z() + 1;
				lip = across == along ? lip : Math.min(lip, ground[(x - x0) * deep + z - z0]);
			}
		}
		int top = Math.min(lip, level - 1);
		int start = Math.min(from, top);
		if (start <= bottom) {
			return null;
		}
		double cost = Double.MAX_VALUE;
		int low = top + 1;
		int digs = 0;
		int holes = 0;
		int allDigs = 0;
		int allHoles = 0;
		double sum = extra;
		for (int step = top; step >= start; step--) {
			long part = step(well, step, lip);
			int put = (int) (part >> 32 & 0xffff);
			if (part < 0 || allHoles + put > carried) {
				break;
			}
			allHoles += put;
			allDigs += (int) (part >> 48);
			sum += (int) part;
			int rest = step - start;
			double total = sum + (double) missing * rest + (double) NO_BLOCKS * Math.max(0, rest - (carried - allHoles));
			if (total <= cost) {
				cost = total;
				low = step;
				digs = allDigs;
				holes = allHoles;
			}
		}
		if (low > top) {
			return null;
		}
		BlockPos base = home.exit();
		double up = home.supplies() == null ? 0 : base.getY() - top - 1;
		double away = well.distance(base);
		cost += BLOCK_AWAY * Math.sqrt(away * away + up * up);
		int owner = home.area.owner(well.x(), well.z());
		cost += owner > rank || home.area.owner(well.x() + 1, well.z() + 1) > rank ? GOES_LATER : 0;
		return new Place(well, top, low, lip, digs, holes, cost);
	}

	/** What one step takes: blocks to dig, blocks to place and the cost, packed into one number. Negative when it can't be done. */
	private long step(Well well, int step, int lip) {
		int x = well.stepX(step);
		int z = well.stepZ(step);
		long digs = 0;
		long holes = 0;
		int cost = 0;
		int under = at(x, step, z);
		switch (under & KIND) {
			case FREE -> {
				holes++;
				cost += PUT_STEP;
			}
			case LOOSE -> cost += DIG_LOOSE;
			case WET -> {
				return -1;
			}
			default -> {
				if ((under & FLOOR) == 0) {
					return -1;
				}
			}
		}
		if ((under & OFF) != 0) {
			return -1;
		}
		for (int y = step + 1; y <= step + Well.ROOM; y++) {
			int cell = at(x, y, z);
			int kind = cell & KIND;
			if ((cell & OFF) != 0 || kind == WET || kind == HARD) {
				return -1;
			}
			digs += kind == FREE ? 0 : 1;
			cost += kind == ROCK ? dig : kind == LOOSE ? DIG_LOOSE : 0;
			for (int i = 0; y <= lip && i < 2; i++) {
				BlockPos wall = well.wall(step, y, i == 0);
				int beside = at(wall.getX(), y, wall.getZ()) & KIND;
				if (beside == WET) {
					return -1;
				}
				if (beside == FREE) {
					holes++;
					cost += PUT_WALL;
				}
			}
		}
		return digs << 48 | holes << 32 | cost;
	}
}
