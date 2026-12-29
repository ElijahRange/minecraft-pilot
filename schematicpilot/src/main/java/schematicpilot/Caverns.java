package schematicpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * A long way through the air under a roof, as in the Nether. From block to block such a search never gets anywhere, because there is
 * so much open space. So it goes in steps of three blocks, through cubes that are free as a whole.
 */
final class Caverns {
	private static final int STEP = 3;
	private static final int MAX_CUBES = 5000;
	private static final int MAX_START = 600;
	/** Heads for the target rather than for the shortest way. */
	private static final double EAGER = 1.6;
	/** So far down it looks for ground below a cube. */
	private static final int DROP = 20;
	/** For less than this it is not worth taking off. */
	private static final int WORTH = 24;

	private record Node(BlockPos cube, double cost, double total) { }

	private final Terrain terrain;
	private final BlockPos target;
	private final Map<BlockPos, Boolean> free = new HashMap<>();
	/** Where one can come down, and has been before without getting on from there. */
	private final Set<BlockPos> avoid;

	private Caverns(Terrain terrain, BlockPos target, Set<BlockPos> avoid) {
		this.terrain = terrain;
		this.target = target;
		this.avoid = avoid;
	}

	/** The cells to fly through, from right over the head to where it stands again, or null when that doesn't get it much closer. */
	static List<BlockPos> way(Terrain terrain, BlockPos target, double near, Set<BlockPos> avoid) {
		return new Caverns(terrain, target, avoid).search(near);
	}

	private double away(BlockPos pos) {
		return Math.sqrt(pos.distSqr(target));
	}

	/** Its middle cell. */
	private static BlockPos cube(BlockPos pos) {
		return new BlockPos(Math.floorDiv(pos.getX(), STEP) * STEP + 1, Math.floorDiv(pos.getY(), STEP) * STEP + 1, Math.floorDiv(pos.getZ(), STEP) * STEP + 1);
	}

	private boolean open(BlockPos middle) {
		return free.computeIfAbsent(middle, m -> {
			if (!terrain.loaded(m) || !terrain.bounds.test(m) || m.getY() + 3 >= terrain.level.getMinY() + terrain.level.dimensionType().logicalHeight()) {
				return false;
			}
			for (BlockPos pos : BlockPos.betweenClosed(m.offset(-1, -1, -1), m.offset(1, 1, 1))) {
				if (!terrain.airy(pos)) {
					return false;
				}
			}
			return true;
		});
	}

	private List<BlockPos> search(double near) {
		BlockPos start = terrain.feet();
		List<BlockPos> rise = rise(start.above());
		if (rise == null) {
			return null;
		}
		BlockPos first = cube(rise.getLast());
		double from = away(start);
		PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.total, b.total));
		Map<BlockPos, Double> costs = new HashMap<>();
		Map<BlockPos, BlockPos> before = new HashMap<>();
		Set<BlockPos> done = new HashSet<>();
		open.add(new Node(first, 0, EAGER * away(first)));
		costs.put(first, 0.0);
		BlockPos best = null;
		List<BlockPos> landing = null;
		double least = from - WORTH;
		while (!open.isEmpty() && done.size() < MAX_CUBES) {
			Node node = open.poll();
			if (!done.add(node.cube)) {
				continue;
			}
			double away = away(node.cube);
			if (away < least) {
				List<BlockPos> down = down(node.cube);
				if (down != null) {
					best = node.cube;
					landing = down;
					least = away;
					if (away <= Math.max(near, STEP + 1)) {
						break;
					}
				}
			}
			for (Direction side : Direction.values()) {
				BlockPos next = node.cube.relative(side, STEP);
				if (done.contains(next) || !open(next)) {
					continue;
				}
				double cost = node.cost + STEP;
				if (cost < costs.getOrDefault(next, Double.MAX_VALUE)) {
					costs.put(next, cost);
					before.put(next, node.cube);
					open.add(new Node(next, cost, cost + EAGER * away(next)));
				}
			}
		}
		if (best == null) {
			return null;
		}
		List<BlockPos> cubes = new ArrayList<>();
		for (BlockPos at = best; at != null; at = before.get(at)) {
			cubes.add(at);
		}
		Collections.reverse(cubes);
		List<BlockPos> cells = new ArrayList<>(rise);
		for (BlockPos cube : cubes) {
			line(cells, cube);
		}
		for (BlockPos cell : landing) {
			line(cells, cell);
		}
		Pilot.debug("through the air to " + cells.getLast().toShortString() + " in " + cells.size() + " cells, " + (int) away(cells.getLast()) + " of " + (int) from + " blocks left, " + done.size() + " cubes looked at");
		return cells;
	}

	/** Straight on, one axis after the other, to a cell in the same or the next cube. */
	private static void line(List<BlockPos> cells, BlockPos to) {
		for (BlockPos at = cells.getLast(); !at.equals(to);) {
			int dy = Integer.compare(to.getY(), at.getY());
			int dx = Integer.compare(to.getX(), at.getX());
			int dz = Integer.compare(to.getZ(), at.getZ());
			at = dx != 0 ? at.offset(dx, 0, 0) : dz != 0 ? at.offset(0, 0, dz) : at.offset(0, dy, 0);
			cells.add(at);
		}
	}

	/** From over the head to the nearest cube that is free, block by block. */
	private List<BlockPos> rise(BlockPos from) {
		if (!terrain.airy(from)) {
			return null;
		}
		Map<BlockPos, BlockPos> before = new HashMap<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>(List.of(from));
		before.put(from, from);
		while (!queue.isEmpty() && before.size() < MAX_START) {
			BlockPos at = queue.poll();
			if (open(cube(at))) {
				List<BlockPos> cells = new ArrayList<>(List.of(at));
				for (BlockPos b = at; !before.get(b).equals(b);) {
					b = before.get(b);
					cells.add(b);
				}
				Collections.reverse(cells);
				line(cells, cube(at));
				return cells;
			}
			for (Direction side : Direction.values()) {
				BlockPos next = at.relative(side);
				if (!before.containsKey(next) && terrain.airy(next)) {
					before.put(next, at);
					queue.add(next);
				}
			}
		}
		return null;
	}

	/** Down from there to firm ground, or null. */
	private List<BlockPos> down(BlockPos cube) {
		BlockPos at = cube;
		for (int i = 0; i < DROP; i++) {
			if (terrain.lands(at) && Terrain.id(terrain.state(at.below())).indexOf("lava") < 0) {
				return avoid.contains(at) ? null : List.of(at);
			}
			at = at.below();
			if (!terrain.airy(at) && !terrain.lands(at)) {
				return null;
			}
		}
		return null;
	}
}
