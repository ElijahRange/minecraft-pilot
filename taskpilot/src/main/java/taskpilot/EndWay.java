package taskpilot;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Looks for a way that may lay blocks into the void and dig through islands and city walls. It walks where it can, jumps over small
 * gaps, and with an elytra it flies where that is quicker. All costs are ticks. A part per tick.
 */
final class EndWay {
	/** left: a rough cost from there on. */
	interface Goal {
		boolean there(BlockPos feet);

		double left(int x, int y, int z);

		/** At least how many blocks through the air from there on. */
		default double span(int x, int y, int z) {
			return 0;
		}
	}

	/** What flying takes: to get off the ground, and to come down again. aloft: it is up there already. */
	record Wings(double up, double down, boolean aloft) {
	}

	/** What it means to drop down somewhere. cost: for every block of height. free: landing there takes none of the blocks it may lay. */
	record Falls(double cost, Predicate<BlockPos> free) {
		/** Nobody has to come back up there. */
		static final Falls FREE = new Falls(0, p -> true);
	}

	static final int FREE = 1;
	static final int FLOOR = 2;
	static final int DIG = 4;
	/** Something can be placed here without digging first. */
	static final int OPEN = 8;

	static final double PLACE = 5;
	/** What a block really takes in a city: it has to be dug out somewhere first, and that wears down a pickaxe. */
	static final double WORTH = 15;
	/** For every use of a pickaxe, on top of the time. */
	private static final double WEAR = 6;
	/** Over a gap, with the stop before it. */
	private static final double LEAP = 18;
	private static final int FARTHEST_LEAP = 4;
	/** For a block through the air, in the open and close to walls. */
	private static final double GLIDE = 1.3;
	private static final double SQUEEZE = 2.4;
	/** Coming down on a block that has to be put there first. */
	private static final double PERCH = 8;
	/** With so many more cells to look at, it rather finds a good way soon than the best one late. */
	private static final double HASTE = 1.25;
	private static final double WALK = 4;
	private static final double SLANT = 5.7;
	private static final double STEP = 6;
	/** What was dropped has to be climbed again: once to go on, and once on the way back. */
	static final double UP_AGAIN = 2 * (STEP + PLACE);
	private static final double NEVER = 1.0e9;
	private static final double EYE = 1.27;
	private static final int LIMIT = 50000;
	private static final int FLYING_LIMIT = 150000;
	private static final long NANOS_PER_TICK = 12_000_000;
	private static final int LOWEST = 2;
	private static final int HIGHEST = 250;
	/** A way that ends nowhere near the goal has to lead at least this much closer. */
	private static final double WORTH_IT = 12;
	private static final Set<String> DEADLY = Set.of("fire", "soul_fire", "end_portal", "end_gateway", "nether_portal", "cobweb", "magma_block", "cactus",
			"sweet_berry_bush", "wither_rose", "powder_snow");
	private static final Direction[] SIDES = {Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};

	private static final class Node {
		final int x;
		final int y;
		final int z;
		final boolean air;
		double cost;
		double total;
		int placed;
		Node from;
		boolean closed;

		Node(int x, int y, int z, boolean air) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.air = air;
		}
	}

	private record Entry(Node node, double total) {
	}

	private final Level level;
	private final Bag bag;
	private final Goal goal;
	private final Set<BlockPos> banned;
	private final List<AABB> solid;
	private final int budget;
	private final double placing;
	private final int drop;
	private final Falls falls;
	/** Null without an elytra. */
	private final Wings wings;
	private final Long2ObjectOpenHashMap<Node> nodes = new Long2ObjectOpenHashMap<>();
	private final Long2ObjectOpenHashMap<Node> heights = new Long2ObjectOpenHashMap<>();
	private final Long2ByteOpenHashMap spaces = new Long2ByteOpenHashMap();
	private final Long2ByteOpenHashMap cells = new Long2ByteOpenHashMap();
	private final Map<BlockState, Double> times = new IdentityHashMap<>();
	private final PriorityQueue<Entry> open = new PriorityQueue<>((a, b) -> Double.compare(a.total, b.total));
	private final BlockPos.MutableBlockPos spot = new BlockPos.MutableBlockPos();
	private Node closest;
	private double closestLeft;
	private double startLeft;
	private Node end;
	private int looked;
	private boolean finished;
	private final java.util.BitSet flown = new java.util.BitSet();

	/** solid: creatures nobody can walk through. budget: how many blocks it may lay. drop: how deep it may fall. */
	EndWay(Terrain terrain, Bag bag, BlockPos start, Goal goal, Set<BlockPos> banned, List<AABB> solid, int budget, double placing, int drop, Falls falls, Wings wings) {
		this.level = terrain.level;
		this.bag = bag;
		this.goal = goal;
		this.banned = banned;
		this.solid = solid;
		this.budget = budget;
		this.placing = placing;
		this.drop = drop;
		this.falls = falls;
		this.wings = wings;
		cells.defaultReturnValue((byte) -1);
		spaces.defaultReturnValue((byte) -1);
		boolean aloft = wings != null && wings.aloft();
		Node first = new Node(start.getX(), start.getY(), start.getZ(), aloft);
		(aloft ? heights : nodes).put(start.asLong(), first);
		startLeft = goal.left(first.x, first.y, first.z);
		closest = first;
		closestLeft = startLeft;
		open.add(new Entry(first, startLeft));
	}

	private double left(Node n) {
		double left = goal.left(n.x, n.y, n.z);
		if (wings == null) {
			return left;
		}
		double through = goal.span(n.x, n.y, n.z) * GLIDE + 0.5 * wings.down;
		return HASTE * (n.air ? through : Math.min(left, wings.up + through));
	}

	// ---- Goals ----

	private static double estimate(double flat, double up) {
		return up > 0 ? Math.max(0, flat - up) * WALK * 1.3 + up * 10 : flat * WALK * 1.3 - up * 1.5;
	}

	private static double flat(double dx, double dz) {
		dx = Math.abs(dx);
		dz = Math.abs(dz);
		return Math.max(dx, dz) + 0.42 * Math.min(dx, dz);
	}

	/** The way the search goes through the air: level or straight up and down. less: so much closer is enough. */
	private static double through(double dx, double dy, double dz, double less) {
		return Math.max(0, flat(dx, dz) + Math.abs(dy) - less);
	}

	/** Above or below a place, at any height. Mostly void on the way, so distance counts for more. placing: what a block is worth. */
	static Goal over(BlockPos pos, double radius, double placing) {
		double each = WALK + 0.75 * placing;
		return new Goal() {
			@Override
			public boolean there(BlockPos feet) {
				return flat(feet.getX() - pos.getX(), feet.getZ() - pos.getZ()) <= radius;
			}

			@Override
			public double left(int x, int y, int z) {
				return Math.max(0, flat(x - pos.getX(), z - pos.getZ()) - radius) * each;
			}
		};
	}

	static Goal near(BlockPos pos, double radius) {
		return new Goal() {
			@Override
			public boolean there(BlockPos feet) {
				return flat(feet.getX() - pos.getX(), feet.getZ() - pos.getZ()) <= radius && Math.abs(feet.getY() - pos.getY()) <= Math.max(1, radius);
			}

			@Override
			public double left(int x, int y, int z) {
				return estimate(Math.max(0, flat(x - pos.getX(), z - pos.getZ()) - radius), pos.getY() - y);
			}

			@Override
			public double span(int x, int y, int z) {
				return through(x - pos.getX(), y - pos.getY(), z - pos.getZ(), 2 * Math.max(1, radius));
			}
		};
	}

	/** Close enough to pick up something that lies there. */
	static Goal item(Vec3 at) {
		return new Goal() {
			@Override
			public boolean there(BlockPos feet) {
				double dy = at.y - feet.getY();
				return Math.abs(at.x - feet.getX() - 0.5) <= 1.0 && Math.abs(at.z - feet.getZ() - 0.5) <= 1.0 && dy > -0.6 && dy < 1.8;
			}

			@Override
			public double left(int x, int y, int z) {
				return estimate(Math.max(0, flat(at.x - x - 0.5, at.z - z - 0.5) - 1), at.y - y);
			}

			@Override
			public double span(int x, int y, int z) {
				return through(at.x - x - 0.5, at.y - y, at.z - z - 0.5, 3);
			}
		};
	}

	/** Where the eyes are close enough to a creature or a block, whatever is in between. */
	static Goal reach(AABB box, double distance) {
		return new Goal() {
			@Override
			public boolean there(BlockPos feet) {
				return box.distanceToSqr(new Vec3(feet.getX() + 0.5, feet.getY() + EYE, feet.getZ() + 0.5)) <= distance * distance;
			}

			@Override
			public double left(int x, int y, int z) {
				double dx = Math.max(0, Math.max(box.minX - x - 0.5, x + 0.5 - box.maxX));
				double dz = Math.max(0, Math.max(box.minZ - z - 0.5, z + 0.5 - box.maxZ));
				double up = Math.max(0, box.minY - y - EYE);
				double down = Math.max(0, y + EYE - box.maxY);
				return estimate(Math.max(0, flat(dx, dz) - distance * 0.6), up > 0 ? Math.max(0, up - distance * 0.6) : -down);
			}

			@Override
			public double span(int x, int y, int z) {
				double dx = Math.max(0, Math.max(box.minX - x - 0.5, x + 0.5 - box.maxX));
				double dz = Math.max(0, Math.max(box.minZ - z - 0.5, z + 0.5 - box.maxZ));
				double dy = Math.max(0, Math.max(box.minY - y - EYE, y + EYE - box.maxY));
				return through(dx, dy, dz, 1.6 * distance);
			}
		};
	}

	// ---- Blocks ----

	static int kind(Level level, BlockPos pos, BlockState state) {
		if (state.isAir()) {
			return FREE | OPEN;
		}
		String id = Terrain.id(state);
		if (DEADLY.contains(id) || !state.getFluidState().isEmpty()) {
			return 0;
		}
		int kind = state.getCollisionShape(level, pos).isEmpty() ? FREE : 0;
		if (state.canBeReplaced()) {
			kind |= OPEN;
		}
		// In the middle of a stair one stands on its upper half.
		if ((state.isFaceSturdy(level, pos, Direction.UP) || state.getBlock() instanceof StairBlock) && !(state.getBlock() instanceof ShulkerBoxBlock)) {
			kind |= FLOOR;
		}
		if (soft(id)) {
			kind |= DIG;
		}
		return kind;
	}

	/** What it may dig through: the ground, the city, and what it builds itself. */
	private static boolean soft(String id) {
		return id.startsWith("end_stone") || id.startsWith("purpur") || id.startsWith("chorus") || id.equals("end_rod") || id.endsWith("glass")
				|| id.endsWith("banner") || id.startsWith("dragon_") || id.equals("ladder") || Bag.scaffold(id) || id.endsWith("_planks")
				|| id.equals("stone") || id.equals("deepslate") || id.equals("blackstone");
	}

	private int kind(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		byte known = cells.get(key);
		if (known >= 0) {
			return known;
		}
		spot.set(x, y, z);
		int kind = !level.isLoaded(spot) || y < LOWEST || y > HIGHEST ? 0 : kind(level, spot, level.getBlockState(spot));
		if (banned.contains(spot)) {
			kind &= FREE | FLOOR;
		}
		for (AABB box : solid) {
			if (box.intersects(x, y, z, x + 1, y + 1, z + 1)) {
				kind = 0;
			}
		}
		cells.put(key, (byte) kind);
		return kind;
	}

	private double digTime(int x, int y, int z) {
		spot.set(x, y, z);
		BlockState state = level.getBlockState(spot);
		return times.computeIfAbsent(state, s -> {
			float hardness = s.getDestroySpeed(level, spot);
			return hardness < 0 ? NEVER : 3 + 0.7 * hardness * (bag.canHarvest(s) ? 30 : 100) / bag.toolSpeed(s) + (s.requiresCorrectToolForDrops() ? WEAR : 0);
		});
	}

	/** What it costs to get the body through a cell. */
	private double body(int x, int y, int z) {
		int kind = kind(x, y, z);
		return (kind & FREE) != 0 ? 0 : (kind & DIG) != 0 ? digTime(x, y, z) : NEVER;
	}

	/** What it costs to have something to stand on. */
	private double ground(int x, int y, int z) {
		int kind = kind(x, y, z);
		if ((kind & FLOOR) != 0) {
			return 0;
		}
		return (kind & OPEN) != 0 ? placing : (kind & DIG) != 0 ? digTime(x, y, z) + placing : NEVER;
	}

	// ---- Search ----

	/** Returns true when there is nothing left to do. */
	boolean run() {
		long until = System.nanoTime() + NANOS_PER_TICK;
		while (!finished) {
			Entry entry = open.poll();
			if (entry == null || looked > (wings == null ? LIMIT : FLYING_LIMIT)) {
				finished = true;
				break;
			}
			Node node = entry.node;
			if (node.closed) {
				continue;
			}
			node.closed = true;
			if (node.air) {
				soar(node);
			} else {
				if (goal.there(new BlockPos(node.x, node.y, node.z))) {
					end = node;
					finished = true;
					break;
				}
				double left = goal.left(node.x, node.y, node.z);
				if (left < closestLeft) {
					closest = node;
					closestLeft = left;
				}
				expand(node);
			}
			if ((++looked & 63) == 0 && System.nanoTime() > until) {
				return false;
			}
		}
		return true;
	}

	private void expand(Node n) {
		int x = n.x;
		int y = n.y;
		int z = n.z;
		for (Direction side : SIDES) {
			int nx = x + side.getStepX();
			int nz = z + side.getStepZ();
			double feet = body(nx, y, nz);
			double head = body(nx, y + 1, nz);
			if (feet + head < NEVER) {
				double floor = ground(nx, y - 1, nz);
				add(n, nx, y, nz, WALK + feet + head + floor, floor > 0 ? 1 : 0);
				double lower = body(nx, y - 1, nz);
				if (lower < NEVER) {
					double deep = ground(nx, y - 2, nz);
					add(n, nx, y - 1, nz, STEP + feet + head + lower + deep, deep > 0 ? 1 : 0);
				}
				if (feet + head == 0) {
					fall(n, nx, nz);
					leap(n, side);
				}
			}
			double above = body(x, y + 2, z) + head + body(nx, y + 2, nz);
			if (above < NEVER) {
				double floor = ground(nx, y, nz);
				add(n, nx, y + 1, nz, STEP + above + floor, floor > 0 ? 1 : 0);
			}
		}
		for (int dx = -1; dx <= 1; dx += 2) {
			for (int dz = -1; dz <= 1; dz += 2) {
				if (free(x + dx, y, z) && free(x + dx, y + 1, z) && free(x, y, z + dz) && free(x, y + 1, z + dz) && free(x + dx, y, z + dz)
						&& free(x + dx, y + 1, z + dz)) {
					double floor = ground(x + dx, y - 1, z + dz);
					add(n, x + dx, y, z + dz, SLANT + floor, floor > 0 ? 1 : 0);
				}
			}
		}
		if (wings != null && free(x, y + 2, z) && space(x, y + 1, z) > 0) {
			add(n, x, y + 1, z, wings.up, 0, true);
		}
	}

	/** Jumps over cells with nothing to stand on, onto ground that is there already. */
	private void leap(Node n, Direction side) {
		int y = n.y;
		if (!free(n.x, y + 2, n.z)) {
			return;
		}
		for (int far = 1; far <= FARTHEST_LEAP; far++) {
			int x = n.x + far * side.getStepX();
			int z = n.z + far * side.getStepZ();
			if (!free(x, y, z) || !free(x, y + 1, z) || !free(x, y + 2, z)) {
				return;
			}
			boolean floor = (kind(x, y - 1, z) & FLOOR) != 0;
			if (far > 1) {
				for (int down = 1; down <= drop; down++) {
					int kind = kind(x, y - down, z);
					if ((kind & FLOOR) != 0) {
						int deep = down - 1;
						add(n, x, y - deep, z, LEAP + deep + deep * falls.cost, deep == 0 || falls.free.test(new BlockPos(x, y - deep, z)) ? 0 : deep);
						break;
					}
					if ((kind & FREE) == 0) {
						break;
					}
				}
			}
			if (floor) {
				// From there on it can walk.
				return;
			}
		}
	}

	/** Through the air: to all sides, or down onto something, if need be onto a block it puts there. */
	private void soar(Node n) {
		int x = n.x;
		int y = n.y;
		int z = n.z;
		for (Direction side : SIDES) {
			glide(n, x + side.getStepX(), y, z + side.getStepZ(), 1);
		}
		glide(n, x, y + 1, z, 1);
		glide(n, x, y - 1, z, 1);
		for (int dx = -1; dx <= 1; dx += 2) {
			for (int dz = -1; dz <= 1; dz += 2) {
				if (space(x + dx, y, z) > 0 && space(x, y, z + dz) > 0) {
					glide(n, x + dx, y, z + dz, 1.41);
				}
			}
		}
		int kind = kind(x, y - 1, z);
		if ((kind & FLOOR) != 0) {
			add(n, x, y, z, wings.down, 0, false);
		} else if ((kind & OPEN) != 0) {
			add(n, x, y, z, wings.down + PERCH + placing, 1, false);
		}
	}

	private void glide(Node n, int x, int y, int z, double length) {
		int space = space(x, y, z);
		if (space > 0) {
			add(n, x, y, z, length * (space > 1 ? GLIDE : SQUEEZE), 0, true);
		}
	}

	/** 0: no room for a body. 1: walls close by. 2: nothing around. */
	private int space(int x, int y, int z) {
		long key = BlockPos.asLong(x, y, z);
		byte known = spaces.get(key);
		if (known >= 0) {
			return known;
		}
		int space = free(x, y, z) && free(x, y + 1, z) ? 2 : 0;
		for (int dx = -1; dx <= 1 && space == 2; dx++) {
			for (int dz = -1; dz <= 1 && space == 2; dz++) {
				if (!free(x + dx, y, z + dz) || !free(x + dx, y + 1, z + dz)) {
					space = 1;
				}
			}
		}
		spaces.put(key, (byte) space);
		return space;
	}

	private boolean free(int x, int y, int z) {
		return (kind(x, y, z) & FREE) != 0;
	}

	/** Off an edge, onto ground that is there already. */
	private void fall(Node n, int x, int z) {
		for (int down = 1; down <= drop; down++) {
			int kind = kind(x, n.y - down, z);
			if ((kind & FLOOR) != 0) {
				if (down > 2) {
					int deep = down - 1;
					add(n, x, n.y - deep, z, WALK + 4 + deep + deep * falls.cost, falls.free.test(new BlockPos(x, n.y - deep, z)) ? 0 : deep);
				}
				return;
			}
			if ((kind & FREE) == 0) {
				return;
			}
		}
	}

	private void add(Node from, int x, int y, int z, double cost, int placed) {
		add(from, x, y, z, cost, placed, false);
	}

	private void add(Node from, int x, int y, int z, double cost, int placed, boolean air) {
		if (cost >= NEVER) {
			return;
		}
		int blocks = from.placed + placed;
		if (blocks > budget) {
			return;
		}
		Node node = (air ? heights : nodes).computeIfAbsent(BlockPos.asLong(x, y, z), k -> new Node(x, y, z, air));
		double total = from.cost + cost;
		if (node.closed || (node.from != null && node.cost <= total) || node == from) {
			return;
		}
		node.cost = total;
		node.from = from;
		node.placed = blocks;
		open.add(new Entry(node, total + left(node)));
	}

	/** Every place to stand on, without the first. Null when there is no way worth going. */
	List<BlockPos> steps() {
		Node last = end != null ? end : startLeft - closestLeft >= WORTH_IT ? closest : null;
		if (last == null) {
			return null;
		}
		List<BlockPos> steps = new ArrayList<>();
		flown.clear();
		for (Node node = last; node.from != null; node = node.from) {
			steps.add(new BlockPos(node.x, node.y, node.z));
		}
		int i = steps.size();
		for (Node node = last; node.from != null; node = node.from) {
			flown.set(--i, node.air);
		}
		return steps.reversed();
	}

	/** Which of the steps are in the air. */
	java.util.BitSet flown() {
		return flown;
	}

	/** About how many ticks the way takes, and what it digs and builds. */
	int costs() {
		return (int) (end != null ? end : closest).cost;
	}

	/** Whether the way ends at the goal, and not just closer to it. */
	boolean complete() {
		return end != null;
	}

	/** How many blocks the way takes. */
	int takes() {
		return end != null ? end.placed : closest.placed;
	}

	/** About how many blocks it takes to get all the way, when this one only leads closer. */
	int needs() {
		return end != null ? end.placed : (int) Math.ceil(closest.placed * startLeft / Math.max(1, startLeft - closestLeft));
	}

	int looked() {
		return looked;
	}
}
