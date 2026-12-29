package schematicpilot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;

/** A* route finder. Runs a slice per tick so the game never freezes. Costs are roughly in ticks. */
final class PathSearch {
	enum Move { START, WALK, DIAGONAL, CLIMB, DROP, DIG_DOWN, PILLAR,
		/** Puts a block level with the floor ahead and walks onto it. */
		BRIDGE,
		/** Puts a block one lower ahead, against whatever is under the floor, and steps down onto it. */
		STEP_DOWN,
		/** Straight up or down on a ladder or vine, or up through deep water. */
		LADDER,
		/** Through the air with an elytra. */
		FLY,
		/** Down onto something from there. */
		LAND }

	enum State { RUNNING, FOUND, FAILED }

	interface Goal {
		boolean reached(BlockPos pos);

		double estimate(BlockPos pos);

		/** How many blocks it is through the air at least, or infinity where flying is of no use. */
		default double span(BlockPos pos) {
			return Double.POSITIVE_INFINITY;
		}
	}

	static final class Node {
		final BlockPos pos;
		Node parent;
		Move move = Move.START;
		double cost = Double.MAX_VALUE;
		int pillars;
		boolean closed;
		/** Hangs in the air there, with nothing to stand on. */
		final boolean air;

		Node(BlockPos pos) {
			this(pos, false);
		}

		Node(BlockPos pos, boolean air) {
			this.pos = pos;
			this.air = air;
		}
	}

	private record Entry(Node node, double cost, double total) { }

	private static final double WALK = 4.6;
	private static final double NO = Double.MAX_VALUE;
	/** Cost of losing half a heart in a fall, so any other way down is tried first. */
	private static final double HURT = 40;
	private static final double LAY = 45;
	private static final double DOOR = 15;
	/** For every block of gravel that comes down, and for getting it on the head with walls all around. */
	private static final double LOOSE = 25;
	private static final double BURIED = 200;
	private static final int MAX_NODES = 30000;
	private static final double MAX_HASTE = 9;
	private static final Direction[] SIDES = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
	/** To get into the air with the elytra on, and to come down softly and change back. A little more than it takes, because it wears the elytra. */
	private static final double UP = 14;
	private static final double DOWN = 16;
	/** For a block of the way through the air, and where there is something right beside it. */
	private static final double GLIDE = 1.2;
	private static final double SQUEEZE = 2.4;
	/** The first good way will do. Looking at all the air there is takes too long. */
	private static final double EAGER = 1.25;

	private final Terrain terrain;
	private final Bag bag;
	private final Goal goal;
	private final boolean dig;
	private final int scaffolds;
	private final Map<BlockPos, Node> nodes = new HashMap<>();
	private final Map<Block, Double> digTimes = new HashMap<>();
	private final PriorityQueue<Entry> open = new PriorityQueue<>((a, b) -> Double.compare(a.total, b.total));
	private final BlockPos start;
	/** A very long climb, or digging down a tall column, costs far more than the estimate says. When that gets too much to search, this makes it head straight for the goal. */
	private double haste = 1;
	/** It begins with the head under water, or the job is down there. Only then a way may lead through deep water. */
	private final boolean sunk;
	/** Something alive stands where it begins. The game puts no block there, so it can't stack one up under itself. */
	private final boolean shared;
	private int expanded;
	/** Gives up after so many places, or 0 for the usual. */
	int limit;
	private Node end;
	/** A way may lead through the air. */
	final boolean flies;
	/** It begins up there. */
	private final boolean aloft;
	private final Map<BlockPos, Node> sky = new HashMap<>();
	private final Long2ByteOpenHashMap rooms = new Long2ByteOpenHashMap();

	PathSearch(Terrain terrain, Bag bag, BlockPos start, Goal goal, boolean dig, int scaffolds) {
		this(terrain, bag, start, goal, dig, scaffolds, false, false);
	}

	/** wings: with an elytra. aloft: it hangs in the air already. */
	PathSearch(Terrain terrain, Bag bag, BlockPos start, Goal goal, boolean dig, int scaffolds, boolean wings, boolean aloft) {
		this.terrain = terrain;
		this.bag = bag;
		this.goal = goal;
		this.dig = dig;
		this.scaffolds = scaffolds;
		this.start = start.immutable();
		this.shared = terrain.shared(start);
		this.sunk = terrain.wade || terrain.water(start) && !terrain.passable(start.above());
		this.aloft = aloft;
		this.flies = aloft || wings && !sunk && goal.span(start) < Double.POSITIVE_INFINITY;
		begin();
	}

	private void begin() {
		nodes.clear();
		open.clear();
		expanded = 0;
		sky.clear();
		Node first = new Node(start, aloft);
		first.cost = 0;
		(aloft ? sky : nodes).put(first.pos, first);
		open.add(new Entry(first, 0, left(first)));
	}

	/** What the rest of the way costs at least, or about that when it may fly. */
	private double left(Node node) {
		if (!flies) {
			return goal.estimate(node.pos);
		}
		double far = goal.span(node.pos) * GLIDE + DOWN;
		return EAGER * (node.air ? far : Math.min(goal.estimate(node.pos), UP + far));
	}

	State step(int budget) {
		while (budget-- > 0) {
			Entry entry = open.poll();
			boolean enough = expanded > (limit > 0 ? limit : haste == 1 ? MAX_NODES : MAX_NODES / 2);
			if (entry != null && enough && limit == 0 && haste < MAX_HASTE) {
				haste *= 3;
				begin();
				continue;
			}
			if (entry == null || enough) {
				return State.FAILED;
			}
			Node node = entry.node;
			if (node.closed || entry.cost > node.cost) {
				budget++;
				continue;
			}
			node.closed = true;
			expanded++;
			if (node.air) {
				soar(node);
				continue;
			}
			if (!terrain.hanging(node.pos) && goal.reached(node.pos)) {
				end = node;
				return State.FOUND;
			}
			expand(node);
		}
		return State.RUNNING;
	}


	int expanded() {
		return expanded;
	}

	List<Node> path() {
		List<Node> path = new ArrayList<>();
		for (Node n = end; n != null; n = n.parent) {
			path.add(n);
		}
		Collections.reverse(path);
		return path;
	}

	private void expand(Node node) {
		BlockPos p = node.pos;
		if (!terrain.loaded(p)) {
			return;
		}
		double clearAbove = sum(over(p.above(2)), landslide(p.above(2)));
		boolean raised = terrain.step(p);
		boolean hanging = terrain.hanging(p);
		boolean laid = node.move == Move.PILLAR || node.move == Move.BRIDGE || node.move == Move.STEP_DOWN;
		boolean sticky = !laid && terrain.sticky(p);
		if (flies && !laid && !terrain.ladder(p) && !terrain.water(p) && !terrain.door(p) && room(p.above()) > 0) {
			fly(node, p.above(), UP);
		}

		for (Direction side : SIDES) {
			BlockPos q = p.relative(side);
			if (!terrain.loaded(q) || !terrain.bounds.test(q)) {
				continue;
			}
			if (terrain.step(q)) {
				// Under a low ceiling nobody gets up onto a bed, also when it is higher over the bed itself.
				add(node, q, Move.WALK, sum(WALK, over(q.above()), over(q.above(2)), raised ? 0 : over(p.above(2))), 0);
				continue;
			}
			if (!raised && (terrain.door(q) || terrain.door(q.above())) && way(q) && way(q.above()) && terrain.floor(q.below())) {
				add(node, q, Move.WALK, WALK + DOOR, 0);
				continue;
			}
			double body = sum(clear(q), over(q.above()), raised ? over(q.above(2)) : 0);
			if (terrain.water(q) && terrain.passable(q.above())) {
				// Wading or swimming, whether there is ground right under it or not.
				add(node, q, Move.WALK, WALK * (terrain.rides ? 6 : 2.5), 0);
			} else if (sunk && terrain.water(p) && terrain.water(q) && terrain.water(q.above())) {
				add(node, q, Move.WALK, WALK * 3, 0);
			} else if (terrain.carries(q.below())) {
				add(node, q, Move.WALK, sum(terrain.afloat(q) ? WALK * 1.1 : WALK, body), 0);
			} else if (terrain.ladder(q)) {
				add(node, q, Move.WALK, sum(WALK * 2, body), 0);
			}
			if (terrain.carries(q) && !sticky) {
				add(node, q.above(), Move.CLIMB, sum(8, clearAbove, clear(q.above()), over(q.above(2))), 0);
			}
			if (body < NO && !drop(node, q, body) && !raised && !hanging && node.pillars < scaffolds && !slopes(p.below(), side)) {
				lay(node, q, body);
			}
		}
		if (!raised && !hanging && !terrain.door(p) && !terrain.door(p.above())) {
			diagonals(node);
		}
		BlockPos below = p.below();
		BlockPos head = p.above(2);
		if (terrain.ladder(p) && terrain.ladder(p.above()) && (terrain.ladder(head) || terrain.state(head).getCollisionShape(terrain.level, head).isEmpty())) {
			add(node, p.above(), Move.LADDER, 9, 0);
		}
		if (terrain.water(p) && (terrain.water(p.above()) || terrain.rides && terrain.passable(p.above()))) {
			// Up through deep water, and out on top of it.
			add(node, p.above(), Move.LADDER, sum(10, terrain.water(head) ? 0 : clear(head)), 0);
		}
		if (sunk && terrain.water(below)) {
			add(node, below, Move.LADDER, 10, 0);
		}
		if (hanging) {
			// Down the ladder, or off its end when the ground is close.
			BlockPos land = below;
			for (int fall = 1, drop = terrain.drop(p); fall <= drop && terrain.passable(land); fall++, land = land.below()) {
				if (terrain.ladder(land) || terrain.carries(land.below())) {
					add(node, land, Move.LADDER, 7 * fall, 0);
					break;
				}
			}
		}
		if (dig && !laid && terrain.floor(p.below(2)) && !terrain.passable(below) && !raised) {
			double cost = clear(below);
			add(node, below, Move.DIG_DOWN, sum(cost, terrain.placed.contains(below) ? 6 : 30), 0);
		}
		boolean snow = terrain.deepSnow(p) && terrain.mayBreak(p);
		if (!sticky && !(shared && node.move == Move.START) && node.pillars < scaffolds && (!raised && !hanging && terrain.yields(p) || snow) && !terrain.water(p) && !terrain.noClimbing.test(p) && !terrain.lid(p) && p.getY() <= terrain.level.getMaxY()) {
			// On water it first has to put a block into that.
			double base = !terrain.afloat(p) ? 0 : anchored(below) && terrain.bounds.test(below) && !terrain.noClimbing.test(below) ? LAY + terrain.placeCost.applyAsDouble(below) : NO;
			add(node, p.above(), Move.PILLAR, sum(snow ? 35 : 22, base, clearAbove, terrain.placeCost.applyAsDouble(p), landslide(head) > 0 ? BURIED : 0), base > 0 ? 2 : 1);
		}
	}

	/** From one place in the air to those around it, and down onto the ground right below. */
	private void soar(Node node) {
		BlockPos p = node.pos;
		for (Direction side : Direction.values()) {
			BlockPos q = p.relative(side);
			int room = room(q);
			if (room > 0) {
				fly(node, q, room > 1 ? GLIDE : SQUEEZE);
			}
		}
		for (int dx = -1; dx <= 1; dx += 2) {
			for (int dz = -1; dz <= 1; dz += 2) {
				BlockPos q = p.offset(dx, 0, dz);
				int room = room(q);
				if (room > 0 && room(p.offset(dx, 0, 0)) > 0 && room(p.offset(0, 0, dz)) > 0) {
					fly(node, q, 1.42 * (room > 1 ? GLIDE : SQUEEZE));
				}
			}
		}
		BlockPos below = p.below();
		if (terrain.lands(p) && terrain.bounds.test(p)) {
			add(node, p, Move.LAND, DOWN, 0);
		} else if (terrain.lands(below) && terrain.bounds.test(below)) {
			// Onto a slab.
			add(node, below, Move.LAND, DOWN, 0);
		}
	}

	private void fly(Node from, BlockPos to, double cost) {
		if (!terrain.bounds.test(to)) {
			return;
		}
		Node node = sky.computeIfAbsent(to, p -> new Node(p, true));
		enter(from, node, Move.FLY, cost, 0);
	}

	/** Whether the body fits there in flight: 0 not at all, 1 with something close by, 2 with room on all sides. */
	private int room(BlockPos pos) {
		long key = pos.asLong();
		int known = rooms.get(key);
		if (known > 0) {
			return known - 1;
		}
		int room = !terrain.loaded(pos) || !terrain.airy(pos) ? 0 : terrain.spacious(pos) ? 2 : 1;
		rooms.put(key, (byte) (room + 1));
		return room;
	}

	/** Returns true when stepping over the edge ends on solid ground close by, or when there is no edge. Over anything deeper a bridge is worth a thought, or it would have to climb all the way up again. */
	private boolean drop(Node node, BlockPos q, double body) {
		if (terrain.carries(q.below())) {
			return true;
		}
		BlockPos land = q.below();
		if (terrain.wade && terrain.water(land)) {
			add(node, land, Move.DROP, sum(body, WALK * 2.5), 0);
			return true;
		}
		double cost = sum(body, clear(land));
		int drop = terrain.drop(q);
		int safe = terrain.safeDrop(q);
		for (int fall = 1; fall <= drop && cost < NO; fall++) {
			if (fall > safe) {
				cost += HURT;
			}
			if (terrain.water(land) || terrain.carries(land.below()) || terrain.ladder(land)) {
				if (!terrain.bounds.test(land)) {
					// Far down past the column it is meant to get onto, for example.
					return false;
				}
				add(node, land, Move.DROP, cost + WALK + 2 * fall, 0);
				return fall <= Terrain.SAFE_DROP;
			}
			land = land.below();
			if (terrain.passable(land) && !terrain.headroom(land)) {
				// It would end up on top of that, not below it.
				return false;
			}
			if (!terrain.passable(land)) {
				if ((terrain.water(land) || terrain.step(land)) && terrain.bounds.test(land)) {
					add(node, land, Move.DROP, cost + WALK + 2 * fall, 0);
					return fall <= Terrain.SAFE_DROP;
				}
				return false;
			}
		}
		return false;
	}

	/** Over a drop, a block can be placed to walk on. */
	private void lay(Node node, BlockPos q, double body) {
		BlockPos level = q.below();
		if (terrain.afloat(node.pos) ||!terrain.yields(level) || !terrain.bounds.test(level) || terrain.noClimbing.test(level) || terrain.lid(level) || terrain.level.isOutsideBuildHeight(level)) {
			return;
		}
		add(node, q, Move.BRIDGE, sum(LAY, body, terrain.placeCost.applyAsDouble(level)), 1);
		BlockPos lower = level.below();
		if (!terrain.passable(level) || !terrain.yields(lower)) {
			return;
		}
		for (Direction side : SIDES) {
			if (terrain.anchor(lower.relative(side))) {
				add(node, level, Move.STEP_DOWN, sum(LAY + 5, body, terrain.placeCost.applyAsDouble(lower)), 1);
				return;
			}
		}
	}

	/** The low side of a stair. Leaning out over it, the player stands in the very place where the next block has to go. */
	private boolean slopes(BlockPos floor, Direction side) {
		net.minecraft.world.level.block.state.BlockState state = terrain.state(floor);
		return state.getBlock() instanceof net.minecraft.world.level.block.StairBlock
				&& state.getValue(net.minecraft.world.level.block.StairBlock.HALF) == net.minecraft.world.level.block.state.properties.Half.BOTTOM
				&& state.getValue(net.minecraft.world.level.block.StairBlock.FACING) == side.getOpposite();
	}

	/** Something beside this place that a block can be put against. */
	private boolean anchored(BlockPos pos) {
		for (Direction side : SIDES) {
			if (terrain.anchor(pos.relative(side))) {
				return true;
			}
		}
		return false;
	}

	private void diagonals(Node node) {
		BlockPos p = node.pos;
		for (int dx = -1; dx <= 1; dx += 2) {
			for (int dz = -1; dz <= 1; dz += 2) {
				BlockPos q = p.offset(dx, 0, dz);
				if (terrain.bounds.test(q) && terrain.carries(q.below()) && open(q) && open(p.offset(dx, 0, 0)) && open(p.offset(0, 0, dz))) {
					add(node, q, Move.DIAGONAL, WALK * 1.42, 0);
				}
			}
		}
	}

	private boolean way(BlockPos pos) {
		return terrain.passable(pos) || terrain.door(pos);
	}

	private boolean open(BlockPos feet) {
		return terrain.passable(feet) && terrain.headroom(feet.above());
	}

	/** What it takes to get the head through there. */
	private double over(BlockPos pos) {
		return terrain.passable(pos) && !terrain.headroom(pos) ? NO : clear(pos);
	}

	BlockPos start() {
		return start;
	}

	private void add(Node from, BlockPos pos, Move move, double cost, int pillars) {
		if (cost >= NO) {
			return;
		}
		enter(from, nodes.computeIfAbsent(pos.immutable(), Node::new), move, cost, pillars);
	}

	private void enter(Node from, Node node, Move move, double cost, int pillars) {
		double total = from.cost + cost;
		if (node.closed || total >= node.cost) {
			return;
		}
		node.cost = total;
		node.parent = from;
		node.move = move;
		node.pillars = from.pillars + pillars;
		open.add(new Entry(node, total, total + haste * left(node)));
	}

	/** Ticks needed to make this block passable, or NO when it must not be broken. */
	private double clear(BlockPos pos) {
		if (terrain.passable(pos)) {
			return 0;
		}
		if (!dig || !terrain.mayBreak(pos) || !sunk && floods(pos)) {
			return NO;
		}
		if (terrain.fleeting.test(pos)) {
			return 1;
		}
		BlockState state = terrain.state(pos);
		return 6 + terrain.digCost.applyAsDouble(pos) + digTimes.computeIfAbsent(state.getBlock(), b -> {
			double hardness = Math.max(0, state.getDestroySpeed(terrain.level, pos));
			return hardness * (bag.canHarvest(state) ? 30 : 100) / bag.toolSpeed(state);
		});
	}

	private static final int BED = 32;

	/** The bottom of a lake is sand or gravel more often than not. Dug away underneath, it comes down and the lake with it. */
	private boolean floods(BlockPos pos) {
		BlockPos up = pos.above();
		for (int n = 0; n < BED && terrain.state(up).getBlock() instanceof FallingBlock; n++, up = up.above()) {
			for (Direction side : SIDES) {
				if (terrain.liquid(up.relative(side))) {
					return true;
				}
			}
			if (terrain.liquid(up.above())) {
				return true;
			}
		}
		return false;
	}

	/** Gravel and sand that would come down on the player when this block over it is dug out. */
	private double landslide(BlockPos pos) {
		if (!Buried.on || terrain.passable(pos)) {
			return 0;
		}
		double cost = 0;
		for (BlockPos up = terrain.state(pos).getBlock() instanceof FallingBlock ? pos : pos.above(); terrain.state(up).getBlock() instanceof FallingBlock
				&& cost < BURIED; up = up.above()) {
			cost += LOOSE;
		}
		return cost;
	}

	private static double sum(double... parts) {
		double total = 0;
		for (double part : parts) {
			if (part >= NO) {
				return NO;
			}
			total += part;
		}
		return total;
	}

	private static double distance(BlockPos a, BlockPos b, double slack) {
		double dx = Math.abs(a.getX() - b.getX());
		double dz = Math.abs(a.getZ() - b.getZ());
		double flat = Math.max(dx, dz) + 0.42 * Math.min(dx, dz);
		double dy = b.getY() - a.getY();
		double vertical = dy > 0 ? Math.max(0, dy - slack - 1) * 8 : Math.max(0, -dy - slack) * 3;
		return Math.max(0, flat - slack) * WALK + vertical;
	}

	/** The same through the air, in blocks. */
	private static double through(BlockPos a, BlockPos b, double slack) {
		double dx = Math.abs(a.getX() - b.getX());
		double dz = Math.abs(a.getZ() - b.getZ());
		double flat = Math.max(dx, dz) + 0.42 * Math.min(dx, dz);
		return Math.max(0, flat - slack) + Math.max(0, Math.abs(a.getY() - b.getY()) - slack);
	}

	private static double through(BlockPos a, List<BlockPos> targets, double slack) {
		double best = Double.POSITIVE_INFINITY;
		for (BlockPos target : targets) {
			best = Math.min(best, through(a, target, slack));
		}
		return best;
	}

	/** Out of the air, onto whatever there is to stand on. */
	static Goal down(Terrain terrain) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return true;
			}

			@Override
			public double estimate(BlockPos pos) {
				return 0;
			}

			@Override
			public double span(BlockPos pos) {
				return Math.max(0, pos.getY() - terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, pos.getX(), pos.getZ()));
			}
		};
	}

	/** Anywhere with the head out of the water. */
	static Goal air(Terrain terrain) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return !terrain.water(pos) || terrain.passable(pos.above());
			}

			@Override
			public double estimate(BlockPos pos) {
				return 0;
			}
		};
	}

	/** How far around it looks for land to come out on, and what a block upwards and one to the side cost at least on the way there, about. */
	private static final int LAND = 64;
	private static final double RISE = 28;
	private static final double ASIDE = 8;

	/** Out in the open, where one can take off for a long flight. From below a lake that is not straight up, but where there is land beside it. */
	static Goal sky(Terrain terrain, java.util.function.Predicate<BlockPos> open) {
		BlockPos from = terrain.feet();
		double[] rest = land(terrain, from, terrain.water(from));
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return open.test(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				int x = pos.getX() - from.getX() + LAND;
				int z = pos.getZ() - from.getZ() + LAND;
				double there = x < 0 || z < 0 || x > 2 * LAND || z > 2 * LAND ? NO : rest[x * (2 * LAND + 1) + z];
				return there >= NO ? Math.max(0, top(terrain, pos.getX(), pos.getZ()) - pos.getY()) * WALK : Math.max(0, there - pos.getY() * RISE);
			}
		};
	}

	private static int top(Terrain terrain, int x, int z) {
		return terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z);
	}

	/** For each column the least it takes from there up to dry land, counted from height 0. */
	private static double[] land(Terrain terrain, BlockPos from, boolean wet) {
		int width = 2 * LAND + 1;
		double[] rest = new double[width * width];
		boolean[] dry = new boolean[width * width];
		for (int x = 0; x < width; x++) {
			for (int z = 0; z < width; z++) {
				BlockPos pos = from.offset(x - LAND, 0, z - LAND);
				dry[x * width + z] = terrain.loaded(pos) && (wet || terrain.state(pos.atY(top(terrain, pos.getX(), pos.getZ()) - 1)).getFluidState().isEmpty());
			}
		}
		for (int x = 0; x < width; x++) {
			for (int z = 0; z < width; z++) {
				// Right at the bank the water would come in.
				boolean fits = x > 0 && z > 0 && x < width - 1 && z < width - 1;
				for (int dx = -1; fits && dx <= 1; dx++) {
					fits = dry[(x + dx) * width + z - 1] && dry[(x + dx) * width + z] && dry[(x + dx) * width + z + 1];
				}
				double least = fits ? top(terrain, from.getX() + x - LAND, from.getZ() + z - LAND) * RISE : NO;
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
		return rest;
	}

	private static double aside(double cost) {
		return cost >= NO ? NO : cost + ASIDE;
	}

	/** Stand exactly on one block. */
	static Goal at(BlockPos target) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.equals(target);
			}

			@Override
			public double estimate(BlockPos pos) {
				return distance(pos, target, 0);
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, target, 0);
			}
		};
	}

	/** Stand close enough to pick up a dropped item. */
	static Goal near(BlockPos target) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return Math.abs(pos.getX() - target.getX()) + Math.abs(pos.getZ() - target.getZ()) <= 1
						&& Math.abs(pos.getY() - target.getY()) <= 1;
			}

			@Override
			public double estimate(BlockPos pos) {
				return distance(pos, target, 1);
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, target, 1);
			}
		};
	}

	/** Get to a height, a few blocks along a direction so the way back is a staircase. */
	static Goal height(int y) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.getY() == y;
			}

			@Override
			public double estimate(BlockPos pos) {
				// About what it takes to dig a step. With much less it looks through a whole cave before it digs.
				return Math.abs(pos.getY() - y) * 25;
			}
		};
	}

	/** Some blocks nearer to a place inside the ground. Digging takes so much longer than walking that the estimate says so, or it would look at everything around first. */
	static Goal toward(BlockPos from, BlockPos to, double step, double close) {
		double enough = Math.max(close, Math.sqrt(from.distSqr(to)) - step);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return Math.sqrt(pos.distSqr(to)) <= enough;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, Math.sqrt(pos.distSqr(to)) - enough) * 25;
			}
		};
	}

	/** Stand somewhere that can dig at least one of the targets. Plans a little closer than the real limit. */
	static Goal reach(Terrain terrain, Collection<BlockPos> targets) {
		return reach(terrain, targets, terrain.farHand());
	}

	/** far: with the longer reach, if there is one. */
	static Goal reach(Terrain terrain, Collection<BlockPos> targets, boolean far) {
		List<BlockPos> list = List.copyOf(targets);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = eyeAt(terrain, pos);
				for (BlockPos target : list) {
					if (canReach(terrain, eye, target, far, true)) {
						return true;
					}
				}
				return false;
			}

			@Override
			public double estimate(BlockPos pos) {
				double best = Double.MAX_VALUE;
				for (BlockPos target : list) {
					best = Math.min(best, distance(pos, target, far ? 4.8 : 4));
				}
				return best;
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, list, far ? 4.8 : 4);
			}
		};
	}

	/** Stand so close that one of the blocks is in reach of someone who can dig through walls. */
	static Goal within(Terrain terrain, Collection<BlockPos> targets) {
		List<BlockPos> list = List.copyOf(targets);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = eyeAt(terrain, pos);
				return list.stream().anyMatch(target -> FarDig.distance(eye, target) < FarDig.PLAN_REACH);
			}

			@Override
			public double estimate(BlockPos pos) {
				double best = Double.MAX_VALUE;
				for (BlockPos target : list) {
					best = Math.min(best, distance(pos, target, 6));
				}
				return best;
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, list, 6);
			}
		};
	}

	/** Stand somewhere with a clear view of a block, or of one face of it when face is given. */
	static Goal see(Terrain terrain, BlockPos block, Direction face, boolean notOver) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				if (notOver && pos.getX() == block.getX() && pos.getZ() == block.getZ()) {
					return false;
				}
				return terrain.aimFrom(eyeAt(terrain, pos), block, face, terrain.planReach(), 0) != null;
			}

			@Override
			public double estimate(BlockPos pos) {
				return distance(pos, block, terrain.planReach());
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, block, terrain.planReach());
			}
		};
	}

	/** Stand anywhere that passes a test, looking near these positions first. */
	static Goal build(Collection<BlockPos> cells, java.util.function.Predicate<BlockPos> works) {
		List<BlockPos> list = List.copyOf(cells);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return works.test(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				double best = Double.MAX_VALUE;
				for (BlockPos cell : list) {
					best = Math.min(best, distance(pos, cell, 4));
				}
				return best;
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, list, 4);
			}
		};
	}

	/** Get within some distance of a spot. */
	/** The same, but not inside the site, where a jump down can end in a shaft with no way out. */
	static Goal outside(Goal goal, java.util.function.Predicate<BlockPos> site) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return !site.test(pos) && goal.reached(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				return goal.estimate(pos);
			}

			@Override
			public double span(BlockPos pos) {
				return goal.span(pos);
			}
		};
	}

	/** The same, but out from under the ground, as a spot right below it is of no use. */
	static Goal surfaced(Goal goal, BlockPos target, java.util.function.Predicate<BlockPos> under) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return goal.reached(pos) && !under.test(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				return under.test(pos) ? Math.max(goal.estimate(pos), distance(pos, pos.atY(target.getY()), 0)) : goal.estimate(pos);
			}

			@Override
			public double span(BlockPos pos) {
				return under.test(pos) ? Math.max(goal.span(pos), target.getY() - pos.getY()) : goal.span(pos);
			}
		};
	}

	/** The same for all of them at once, and not right above one, which would be under its feet then. */
	static Goal all(Terrain terrain, Collection<BlockPos> targets) {
		List<BlockPos> list = List.copyOf(targets);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = eyeAt(terrain, pos);
				for (BlockPos target : list) {
					if (FarDig.distance(eye, target) >= FarDig.PLAN_REACH || target.getY() < pos.getY() && target.getX() == pos.getX() && target.getZ() == pos.getZ()) {
						return false;
					}
				}
				return true;
			}

			@Override
			public double estimate(BlockPos pos) {
				double most = 0;
				for (BlockPos target : list) {
					most = Math.max(most, distance(pos, target, 6));
				}
				return most;
			}

			@Override
			public double span(BlockPos pos) {
				double most = 0;
				for (BlockPos target : list) {
					most = Math.max(most, through(pos, target, 6));
				}
				return most;
			}
		};
	}

	static Goal closer(BlockPos target, double distance) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.distSqr(target) <= distance * distance;
			}

			@Override
			public double estimate(BlockPos pos) {
				return distance(pos, target, distance * 0.7);
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, target, distance * 0.7);
			}
		};
	}
	/** Get some distance along a direction, without being picky about where exactly. */
	static Goal ahead(BlockPos from, Direction heading, int distance) {
		return new Goal() {
			private int along(BlockPos pos) {
				return (pos.getX() - from.getX()) * heading.getStepX() + (pos.getZ() - from.getZ()) * heading.getStepZ();
			}

			@Override
			public boolean reached(BlockPos pos) {
				return along(pos) >= distance && Math.abs(pos.getY() - from.getY()) <= 4;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, distance - along(pos)) * WALK;
			}
		};
	}

	/** Get some distance away from a spot. */
	static Goal away(BlockPos from, double distance) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.distSqr(from) >= distance * distance;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, distance - Math.sqrt(pos.distSqr(from))) * WALK;
			}
		};
	}

	/** The middle of a block is at most this far from the eye when its nearest corner is just in reach. */
	private static final double FAR_EDGE = 6.1;

	private static Vec3 eyeAt(Terrain terrain, BlockPos feet) {
		return new Vec3(feet.getX() + 0.5, terrain.standY(feet) + 1.62, feet.getZ() + 0.5);
	}

	static boolean canReach(Terrain terrain, BlockPos target) {
		return canReach(terrain, target, terrain.farHand());
	}

	static boolean canReach(Terrain terrain, BlockPos target, boolean far) {
		return canReach(terrain, terrain.player.getEyePosition(), target, far, false);
	}

	/** plan: for a spot to go to, so with something to spare. */
	private static boolean canReach(Terrain terrain, Vec3 eye, BlockPos target, boolean far, boolean plan) {
		Vec3 center = Vec3.atCenterOf(target);
		double away = eye.distanceTo(center);
		if (!far) {
			if (away > (plan ? 3.9 : 4.3)) {
				return false;
			}
		} else if (away > (plan ? terrain.planReach() : terrain.player.blockInteractionRange() - 0.05)) {
			// The near side of a block can be in reach although its middle is not.
			return !plan && away < FAR_EDGE && terrain.aimAt(target, null) != null;
		}
		BlockHitResult hit = terrain.clip(eye, center);
		return hit == null || hit.getBlockPos().equals(target) || terrain.mayBreak(hit.getBlockPos());
	}
}
