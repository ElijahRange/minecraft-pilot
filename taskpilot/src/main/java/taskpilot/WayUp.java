package taskpilot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Finds a way up to the surface: straight up as long as that is safe, and round whatever must not be opened. Only plans, a slice per
 * tick. Costs are roughly in ticks, with more on top for everything but going straight up.
 */
final class WayUp {
	/** UP puts a block underfoot, SWIM comes up through water. */
	enum Move { START, UP, SIDE, CLIMB, DROP, SWIM }

	enum State { RUNNING, FOUND, FAILED }

	/** What it is ready to do. Each one more than the one before. */
	enum Reach { NEAR, FAR, SEALS }

	static final class Node {
		final BlockPos pos;
		Node parent;
		Move move = Move.START;
		double cost = Double.MAX_VALUE;
		/** Blocks to climb with that would be left by then. */
		int stock;
		boolean closed;
		/** What it costs to be here at all, and what is left to go at best. */
		double danger;
		double rest;

		Node(BlockPos pos) {
			this.pos = pos;
		}
	}

	/** What there is to know about a block and the six around it, in the order of Direction. Looked up once for each plan. */
	private static final class Cell {
		boolean passable;
		boolean lava;
		boolean liquid;
		boolean diggable;
		boolean gives;
		double dig;
		int lavaSides;
		int wetSides;
		int fillable;
	}

	private record Entry(Node node, double cost, double total) { }

	/** What it climbs with, the most ordinary first. Nothing here is worth keeping. */
	private static final List<String> FILLERS = List.of("cobbled_deepslate", "cobblestone", "dirt", "netherrack", "granite", "diorite", "andesite", "tuff",
			"deepslate", "stone", "sandstone", "red_sandstone", "coarse_dirt");
	private static final Map<String, String> GIVES = Map.of("stone", "cobblestone", "deepslate", "cobbled_deepslate", "grass_block", "dirt", "podzol", "dirt", "mycelium", "dirt");
	private static final Direction[] ALL = Direction.values();
	private static final Direction[] NONE = {};
	private static final Direction[] SIDES = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

	/** Milliseconds of each tick. More would be felt. */
	private static final double TIME_PER_TICK = 12;
	private static final int[] MAX_NODES = {60000, 120000, 120000};
	/** When that is not enough it goes as far up as it has found a way, if that is worth it. */
	private static final int PART = 8;
	private static final int[] RADIUS = {24, 56, 56};
	private static final int DOWN = 12;
	/** Holes are told from land by what is around, this far. */
	private static final int LAND_RADIUS = 48;
	private static final int LAND_STEP = 3;
	private static final int LAND_BELOW = 6;
	private static final int SEA_BELOW = 5;

	private static final double UP = 10;
	/** For the guess of what is left: a block to the side, and how much to trust it. */
	private static final double ASIDE = 10;
	private static final double TRUST = 1.2;
	/** Through the middle of a cave, where everything can see the player. */
	private static final double EXPOSED = 12;
	private static final double WALK = 6;
	private static final double SIDEWAYS = 36;
	private static final double STEP = 14;
	private static final double STAIR = 50;
	private static final double FALL = 6;
	private static final double SWIM = 100;
	private static final double SWIM_EACH = 3;
	private static final double SEAL_WATER = 20;
	private static final double SEAL_LAVA = 150;
	private static final double NEAR_LAVA = 30;
	private static final double LOOSE = 12;
	/** Gravel that hangs over open air comes down on the player. */
	private static final double HANGING = 60;
	private static final double SCULK = 40;
	private static final double SCULK_NEAR = 9;
	/** Without air for longer than this many blocks it doesn't go. */
	private static final int DEEPEST = 45;
	/** So close to the surface it is more likely somebody's floor than a geode. */
	private static final int SHALLOW = 16;

	private final Terrain terrain;
	private final Bag bag;
	private final Keepout keepout;
	private final Set<BlockPos> avoid;
	private final Reach reach;
	private final boolean strict;
	private final BlockPos start;
	private final int radius;
	private final int lowest;
	private final double each;
	/** For each column the least it takes from there up to land, counted from height 0. */
	private final double[] rest;
	private final int width;
	private final Long2ObjectOpenHashMap<Cell> cells = new Long2ObjectOpenHashMap<>();
	private long nanos;
	private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
	private final PriorityQueue<Entry> open = new PriorityQueue<>((a, b) -> Double.compare(a.total, b.total));
	private final Map<Block, Double> digTimes = new HashMap<>();
	private final Set<BlockPos> sculk = new HashSet<>();
	private int expanded;
	private Node end;
	private Node best;

	// What the step it is looking at would take.
	private double cost;
	private int used;
	private int gained;

	/** avoid: what has turned out not to work. strict: there is no way to get more blocks than it has. */
	WayUp(Terrain terrain, Bag bag, Keepout keepout, Set<BlockPos> avoid, BlockPos start, int stock, Reach reach, boolean strict) {
		this.terrain = terrain;
		this.bag = bag;
		this.keepout = keepout;
		this.avoid = avoid;
		this.start = start.immutable();
		this.reach = reach;
		this.strict = strict;
		this.radius = RADIUS[reach.ordinal()];
		this.lowest = lowest(terrain, start);
		this.each = UP + 0.9 * Math.min(60, digTime(start.getY() < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState()));
		this.width = 2 * radius + 1;
		this.rest = new double[width * width];
		guess();
		listen();
		Node first = new Node(this.start);
		first.cost = 0;
		first.stock = stock;
		first.rest = rest(this.start);
		nodes.put(this.start.asLong(), first);
		if (first.rest < Double.MAX_VALUE) {
			open.add(new Entry(first, 0, 0));
		}
	}

	/** Every column with land on it, and from there outwards. */
	private void guess() {
		for (int x = 0; x < width; x++) {
			for (int z = 0; z < width; z++) {
				BlockPos pos = start.offset(x - radius, 0, z - radius);
				double least = Double.MAX_VALUE;
				if (terrain.loaded(pos)) {
					int top = top(terrain, pos);
					if (top >= lowest && ends(pos.atY(top))) {
						least = top * each;
					}
				}
				least = x > 0 ? Math.min(least, aside(rest[(x - 1) * width + z])) : least;
				rest[x * width + z] = z > 0 ? Math.min(least, aside(rest[x * width + z - 1])) : least;
			}
		}
		for (int x = width - 1; x >= 0; x--) {
			for (int z = width - 1; z >= 0; z--) {
				double least = rest[x * width + z];
				least = x < width - 1 ? Math.min(least, aside(rest[(x + 1) * width + z])) : least;
				rest[x * width + z] = z < width - 1 ? Math.min(least, aside(rest[x * width + z + 1])) : least;
			}
		}
	}

	private static double aside(double cost) {
		return cost == Double.MAX_VALUE ? cost : cost + ASIDE;
	}

	private double rest(BlockPos pos) {
		double from = rest[(pos.getX() - start.getX() + radius) * width + pos.getZ() - start.getZ() + radius];
		return from == Double.MAX_VALUE ? from : Math.max(0, from - pos.getY() * each);
	}

	/** Where sculk listens. It can call a Warden. */
	private void listen() {
		int chunks = radius / 16 + 1;
		for (int x = -chunks; x <= chunks; x++) {
			for (int z = -chunks; z <= chunks; z++) {
				BlockPos in = start.offset(16 * x, 0, 16 * z);
				if (terrain.loaded(in)) {
					for (BlockPos pos : terrain.level.getChunk(SectionPos.blockToSectionCoord(in.getX()), SectionPos.blockToSectionCoord(in.getZ())).getBlockEntitiesPos()) {
						if (Terrain.id(terrain.state(pos)).startsWith("sculk")) {
							sculk.add(pos.immutable());
						}
					}
				}
			}
		}
	}

	BlockPos start() {
		return start;
	}

	State step() {
		long began = System.nanoTime();
		try {
			return search(began);
		} finally {
			nanos += System.nanoTime() - began;
		}
	}

	private State search(long began) {
		for (int i = 1; i % 32 != 0 || (System.nanoTime() - began) / 1.0e6 < TIME_PER_TICK; i++) {
			Entry entry = open.poll();
			if (entry == null || expanded > MAX_NODES[reach.ordinal()]) {
				if (entry != null && reach != Reach.NEAR && best != null) {
					end = best;
					return State.FOUND;
				}
				Pilot.debug("no way up from " + start.toShortString() + " after " + report() + ", " + reach + (strict ? ", with what it has" : ""));
				return State.FAILED;
			}
			Node node = entry.node;
			if (node.closed || entry.cost > node.cost) {
				continue;
			}
			node.closed = true;
			expanded++;
			if (goal(node)) {
				end = node;
				return State.FOUND;
			}
			if (node.pos.getY() >= start.getY() + PART && (best == null || node.rest < best.rest) && node.danger == 0 && (node.move == Move.UP || terrain.floor(node.pos.below()))) {
				best = node;
			}
			expand(node);
		}
		return State.RUNNING;
	}

	String report() {
		return expanded + " places in " + nanos / 1000000 + " ms";
	}

	List<Node> path() {
		List<Node> path = new ArrayList<>();
		for (Node n = end; n != null; n = n.parent) {
			path.add(n);
		}
		Collections.reverse(path);
		return path;
	}

	// ---- The surface ----

	/** The first free height over everything but leaves. */
	static int top(Terrain terrain, BlockPos pos) {
		return terrain.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ());
	}

	/** What counts as land here. At the bottom of a pit or a ravine there is sky above too. */
	static int lowest(Terrain terrain, BlockPos around) {
		int[] tops = new int[(2 * LAND_RADIUS / LAND_STEP + 1) * (2 * LAND_RADIUS / LAND_STEP + 1)];
		int count = 0;
		for (int x = -LAND_RADIUS; x <= LAND_RADIUS; x += LAND_STEP) {
			for (int z = -LAND_RADIUS; z <= LAND_RADIUS; z += LAND_STEP) {
				BlockPos pos = around.offset(x, 0, z);
				if (terrain.loaded(pos)) {
					tops[count++] = top(terrain, pos);
				}
			}
		}
		Arrays.sort(tops, 0, count);
		int sea = terrain.level.getSeaLevel() - SEA_BELOW;
		return count == 0 ? sea : Math.min(sea, tops[count / 2] - LAND_BELOW);
	}

	/** On top of everything here, on something that carries. */
	static boolean surface(Terrain terrain, BlockPos feet, int lowest) {
		return feet.getY() >= lowest && feet.getY() >= top(terrain, feet);
	}

	private boolean goal(Node node) {
		BlockPos pos = node.pos;
		return surface(terrain, pos, lowest) && ends(pos);
	}

	/** Something to stand on that is nobody's roof. */
	private boolean ends(BlockPos pos) {
		BlockPos below = pos.below();
		return terrain.floor(below) ? !Keepout.built(terrain.state(below)) : reach != Reach.NEAR && terrain.water(below);
	}

	// ---- What may be opened ----

	static boolean filler(ItemStack stack) {
		return FILLERS.contains(Bag.id(stack));
	}

	/** The most ordinary kind there is, or null. */
	static String filler(Bag bag) {
		for (String id : FILLERS) {
			if (bag.count(s -> Bag.id(s).equals(id)) > 0) {
				return id;
			}
		}
		return null;
	}

	/** Digging this out gives something to climb with. */
	static boolean gives(Bag bag, BlockState state) {
		String id = Terrain.id(state);
		return FILLERS.contains(GIVES.getOrDefault(id, id)) && bag.canHarvest(state);
	}

	static boolean loose(BlockState state) {
		return state.getBlock() instanceof FallingBlock;
	}

	static boolean besideLava(Terrain terrain, BlockPos pos) {
		for (Direction side : Direction.values()) {
			if (terrain.lava(pos.relative(side))) {
				return true;
			}
		}
		return false;
	}

	/** Gravel on top of this would come down with it, and let out lava from higher up. */
	private static boolean holdsUpLava(Terrain terrain, BlockPos pos) {
		for (BlockPos up = pos.above(); loose(terrain.state(up)); up = up.above()) {
			if (besideLava(terrain, up)) {
				return true;
			}
		}
		return false;
	}

	/** Has to stay whatever happens, leaving aside the lava right beside it. */
	static boolean stays(Terrain terrain, Keepout keepout, BlockPos pos) {
		BlockState state = terrain.state(pos);
		boolean floor = (state.is(Blocks.CALCITE) || state.is(Blocks.SMOOTH_BASALT)) && pos.getY() > top(terrain, pos) - SHALLOW;
		return floor || Keepout.built(state) && !terrain.placed.contains(pos) || keepout.touchesBuilding(pos) || holdsUpLava(terrain, pos);
	}

	private boolean diggable(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return !state.hasBlockEntity() && state.getDestroySpeed(terrain.level, pos) >= 0 && (terrain.natural(state) || terrain.placed.contains(pos))
				&& !avoid.contains(pos) && !stays(terrain, keepout, pos);
	}

	private double digTime(BlockState state) {
		return digTimes.computeIfAbsent(state.getBlock(), b -> {
			double hardness = Math.max(0, state.getDestroySpeed(terrain.level, start));
			double full = hardness * (bag.canHarvest(state) ? 30 : 100) / bag.toolSpeed(state);
			return terrain.digger == null ? full : 1 + Digger.each(full);
		});
	}

	/** Adds what it takes to have this space open. from: where the player is then. Returns false when it has to stay shut. */
	private boolean opens(BlockPos pos, BlockPos from) {
		Cell cell = cell(pos);
		if (cell.passable) {
			// What is open beside lava now can have it running in later.
			return (cell.lavaSides & ~bit(Direction.DOWN)) == 0;
		}
		if (cell.lava) {
			// Turned into rock first.
			if (!lays() || reach != Reach.SEALS || avoid.contains(pos)) {
				return false;
			}
			cost += SEAL_LAVA;
			used++;
		} else if (cell.liquid || !cell.diggable) {
			return false;
		}
		for (Direction side : cell.lavaSides == 0 && cell.wetSides == 0 ? NONE : ALL) {
			BlockPos next = pos.relative(side);
			if (next.getX() == from.getX() && next.getZ() == from.getZ() && next.getY() >= from.getY() && next.getY() <= from.getY() + 1) {
				continue;
			}
			if ((cell.lavaSides & bit(side)) != 0) {
				if (!lays() || reach != Reach.SEALS) {
					return false;
				}
				cost += SEAL_LAVA;
				used++;
			} else if (side != Direction.DOWN && (cell.wetSides & bit(side)) != 0) {
				if (!lays() || (cell.fillable & bit(side)) == 0) {
					return false;
				}
				cost += SEAL_WATER;
				used++;
			}
		}
		cost += cell.dig;
		gained += cell.gives ? 1 : 0;
		return true;
	}

	private static int bit(Direction side) {
		return 1 << side.ordinal();
	}

	private Cell cell(BlockPos pos) {
		Cell cell = cells.get(pos.asLong());
		if (cell != null) {
			return cell;
		}
		cell = new Cell();
		BlockState state = terrain.state(pos);
		cell.passable = terrain.passable(pos);
		cell.lava = terrain.lava(pos);
		cell.liquid = !state.getFluidState().isEmpty();
		for (Direction side : ALL) {
			BlockPos next = pos.relative(side);
			if (terrain.liquid(next)) {
				cell.wetSides |= bit(side);
				cell.lavaSides |= terrain.lava(next) ? bit(side) : 0;
				cell.fillable |= terrain.state(next).canBeReplaced() ? bit(side) : 0;
			}
		}
		if (!cell.passable) {
			cell.diggable = !cell.liquid && diggable(pos);
			BlockState then = cell.lava ? Blocks.COBBLESTONE.defaultBlockState() : state;
			cell.dig = digTime(then);
			cell.gives = gives(bag, then);
		}
		cells.put(pos.asLong(), cell);
		return cell;
	}

	private boolean lays() {
		return terrain.mason != null;
	}

	/** Gravel and sand above this. Returns false when there is water in or on it. */
	private boolean slides(BlockPos pos, double price) {
		for (BlockPos up = pos.above(); loose(terrain.state(up)); up = up.above()) {
			cost += price;
			for (Direction side : Direction.values()) {
				if (terrain.liquid(up.relative(side))) {
					return false;
				}
			}
		}
		return true;
	}

	/** In the middle of open space, without a wall on any side. */
	private boolean wide(BlockPos pos) {
		for (Direction side : SIDES) {
			if (!terrain.passable(pos.relative(side))) {
				return false;
			}
		}
		return true;
	}

	// ---- Steps ----

	private void reset() {
		cost = 0;
		used = 0;
		gained = 0;
	}

	private void expand(Node node) {
		BlockPos p = node.pos;
		if (!terrain.loaded(p)) {
			return;
		}
		up(node, p);
		boolean wet = terrain.water(p);
		for (Direction side : SIDES) {
			BlockPos q = p.relative(side);
			if (Math.abs(q.getX() - start.getX()) > radius || Math.abs(q.getZ() - start.getZ()) > radius || !terrain.loaded(q)) {
				continue;
			}
			side(node, p, q);
			if (!wet) {
				climb(node, p, q);
			}
		}
	}

	private void up(Node node, BlockPos p) {
		BlockPos head = p.above(2);
		if (swim(node, p, head)) {
			return;
		}
		reset();
		if (terrain.water(p) || terrain.occupied(p) && !diggable(p)) {
			return;
		}
		boolean open = terrain.passable(head);
		if (!open && loose(terrain.state(head)) && terrain.passable(head.below())) {
			cost += HANGING;
		}
		if (!opens(head, p) || !slides(head, LOOSE)) {
			return;
		}
		used += terrain.floor(p.below()) || !terrain.water(p.below()) ? 1 : 2;
		cost += UP + (open && wide(head) ? EXPOSED : 0);
		add(node, p.above(), Move.UP);
	}

	/** Up through water that has air on top of it. Returns true when that is the only way up from here. */
	private boolean swim(Node node, BlockPos p, BlockPos head) {
		reset();
		BlockPos from = terrain.water(p) ? p : terrain.water(p.above()) ? p.above() : terrain.water(head) ? head : null;
		if (from == null) {
			if (terrain.passable(head) || !diggable(head) || besideLava(terrain, head)) {
				return false;
			}
			BlockPos above = head.above();
			while (loose(terrain.state(above))) {
				cost += LOOSE;
				above = above.above();
			}
			if (!terrain.water(above)) {
				return false;
			}
			cost += digTime(terrain.state(head)) + SWIM;
			from = above;
		} else if (!from.equals(p)) {
			cost += SWIM;
		}
		BlockPos top = from;
		int depth = 0;
		while (terrain.water(top) && depth <= DEEPEST) {
			if (besideLava(terrain, top)) {
				return from.getY() <= head.getY();
			}
			top = top.above();
			depth++;
		}
		if (depth > DEEPEST || !terrain.passable(top) || !terrain.passable(top.above())) {
			// No air to be had there. A little of it can still be closed off.
			return from.getY() <= head.getY();
		}
		cost += SWIM_EACH * depth;
		add(node, top, Move.SWIM);
		return from.getY() <= head.getY();
	}

	private void side(Node node, BlockPos p, BlockPos q) {
		reset();
		if (terrain.water(q) && terrain.passable(q.above())) {
			// Wading.
			cost = 3 * WALK;
			if (!besideLava(terrain, q)) {
				add(node, q, Move.SIDE);
			}
			return;
		}
		boolean open = terrain.passable(q) && terrain.passable(q.above());
		if (!opens(q.above(), p) || !opens(q, p) || !open && !slides(q.above(), 2 * LOOSE)) {
			return;
		}
		cost += open ? WALK : SIDEWAYS;
		if (terrain.floor(q.below()) || terrain.water(q.below())) {
			add(node, q, Move.SIDE);
			return;
		}
		BlockPos land = q.below();
		for (int fall = 1; fall <= Terrain.SAFE_DROP && terrain.passable(land); fall++) {
			cost += FALL;
			if (terrain.floor(land.below())) {
				if (land.getY() >= start.getY() - DOWN && !besideLava(terrain, land)) {
					add(node, land, Move.DROP);
				}
				return;
			}
			land = land.below();
		}
	}

	private void climb(Node node, BlockPos p, BlockPos q) {
		if (!terrain.floor(q)) {
			return;
		}
		reset();
		BlockPos head = p.above(2);
		boolean open = terrain.passable(head) && terrain.passable(q.above()) && terrain.passable(q.above(2));
		if (!opens(head, p) || !slides(head, 2 * LOOSE) || !opens(q.above(), p) || !opens(q.above(2), p) || !slides(q.above(2), 2 * LOOSE)) {
			return;
		}
		cost += open ? STEP : STAIR;
		add(node, q.above(), Move.CLIMB);
	}

	private void add(Node from, BlockPos pos, Move move) {
		int stock = from.stock + gained - used;
		if (strict && stock < 0 || avoid.contains(pos)) {
			return;
		}
		Node node = nodes.get(pos.asLong());
		if (node == null) {
			node = new Node(pos.immutable());
			node.danger = (nearLava(pos) ? NEAR_LAVA : 0) + (heard(pos) ? SCULK : 0);
			node.rest = rest(pos);
			nodes.put(pos.asLong(), node);
		}
		double total = from.cost + cost + node.danger;
		if (node.closed || total >= node.cost) {
			return;
		}
		node.cost = total;
		node.parent = from;
		node.move = move;
		node.stock = stock;
		open.add(new Entry(node, total, total + TRUST * node.rest));
	}

	/** Not right beside it, but only one block further away. */
	private boolean nearLava(BlockPos pos) {
		for (Direction side : SIDES) {
			BlockPos away = pos.relative(side, 2);
			BlockPos corner = pos.relative(side).relative(side.getClockWise());
			if (terrain.lava(away) || terrain.lava(away.above()) || terrain.lava(corner) || terrain.lava(corner.above())) {
				return true;
			}
		}
		return false;
	}

	private boolean heard(BlockPos pos) {
		for (BlockPos ear : sculk) {
			if (ear.closerThan(pos, SCULK_NEAR)) {
				return true;
			}
		}
		return false;
	}
}
