package taskpilot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;

/** A* route finder. Runs a slice per tick so the game never freezes. Costs are roughly in ticks. */
final class PathSearch {
	enum Move { START, WALK, DIAGONAL, CLIMB, DROP, DIG_DOWN, PILLAR,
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
	/** One block of gravel that has to be dug out of the way after it came down. */
	private static final double LOOSE = 25;
	/** Being in a shaft with gravel coming down on the head. */
	private static final double BURIED = 200;
	/** While mining, for every step right beside lava. Digging a way around is worth it. */
	private static final double LAVA_EDGE = 25;
	/** Opening half a door. */
	private static final double DOOR = 10;
	private static final int MAX_NODES = 30000;
	/** With the longer reach, from the eyes to the nearest point of a block: what the digger takes, and what a route plans with. */
	private static final double FAR_DIG = 5.2;
	private static final double FAR_PLAN = 4.9;
	/** From the feet to the middle of a block, no less than what that comes to. */
	private static final double FAR_SLACK = 5.4;
	/** No point of a block further away than this is within 5.2. */
	private static final double FAR_EDGE = 6.1;
	/** To get into the air with the elytra on, and to come down softly and change back. A little more than it takes, because it wears the elytra. */
	private static final double UP = 14;
	private static final double DOWN = 16;
	/** For a block of the way through the air, and where there is something right beside it. */
	private static final double GLIDE = 1.2;
	private static final double SQUEEZE = 2.4;
	/** The first good way will do. Looking at all the air there is takes too long. */
	private static final double EAGER = 1.25;
	private static final Direction[] SIDES = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

	private final Terrain terrain;
	private final Bag bag;
	private final Goal goal;
	private final boolean dig;
	private final int scaffolds;
	private final boolean wary;
	private final Map<BlockPos, Node> nodes = new HashMap<>();
	private final Map<Block, Double> digTimes = new HashMap<>();
	private final PriorityQueue<Entry> open = new PriorityQueue<>((a, b) -> Double.compare(a.total, b.total));
	private int expanded;
	/** It begins with the head under water. Only then a way may lead through deep water. */
	private final boolean sunk;
	private Node end;
	/** Gives up after so many places, or 0 for the usual. */
	int limit;
	/** A way may lead through the air. */
	final boolean flies;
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
		this.sunk = terrain.water(start) && !terrain.passable(start.above());
		this.wary = terrain.wary || terrain.nether();
		this.flies = aloft || wings && !sunk && goal.span(start) < Double.POSITIVE_INFINITY;
		Node first = new Node(start.immutable(), aloft);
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
			if (entry == null || expanded > (limit > 0 ? limit : MAX_NODES)) {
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
			if (goal.reached(node.pos)) {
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

	/** Something to stand on that will still be there. */
	private boolean floor(BlockPos pos) {
		return terrain.floor(pos) && (terrain.digger == null || !terrain.digger.pending(pos));
	}

	/** The same, or water to walk on. */
	private boolean carries(BlockPos pos) {
		return terrain.carries(pos) && (terrain.digger == null || !terrain.digger.pending(pos));
	}

	private void expand(Node node) {
		BlockPos p = node.pos;
		if (!terrain.loaded(p)) {
			return;
		}
		double clearAbove = sum(clear(p.above(2)), landslide(p.above(2)));
		boolean inDoor = terrain.door(p);
		if (flies && !inDoor && node.move != Move.PILLAR && !terrain.water(p) && !terrain.afloat(p) && room(p.above()) > 0) {
			fly(node, p.above(), UP);
		}
		for (Direction side : SIDES) {
			BlockPos q = p.relative(side);
			if (!terrain.loaded(q) || !terrain.bounds.test(q) || (inDoor && !terrain.through(p, side))) {
				continue;
			}
			double body = sum(enter(q, side), enter(q.above(), side));
			if (terrain.water(q) && terrain.passable(q.above())) {
				// Wading or swimming, whether there is ground right under it or not.
				add(node, q, Move.WALK, WALK * (terrain.rides ? 6 : 2.5), 0);
			} else if (sunk && terrain.water(p) && terrain.water(q) && terrain.water(q.above())) {
				add(node, q, Move.WALK, WALK * 3, 0);
			} else if (carries(q.below())) {
				add(node, q, Move.WALK, sum(terrain.afloat(q) ? WALK * 1.1 : WALK, body), 0);
			}
			if (carries(q)) {
				// Straight up there are walls on all sides, but on stairs there is a way back out of the gravel.
				add(node, q.above(), Move.CLIMB, sum(8, clearAbove, enter(q.above(), side), enter(q.above(2), side)), 0);
			}
			if (body < NO) {
				drop(node, q, body);
			}
		}
		if (inDoor) {
			return;
		}
		diagonals(node);
		BlockPos below = p.below();
		if (terrain.water(p) && (terrain.water(p.above()) || terrain.rides && terrain.passable(p.above()))) {
			// Up through deep water, and out on top of it. Without this there is no way out.
			add(node, p.above(), Move.WALK, sum(10, terrain.water(p.above(2)) ? 0 : clear(p.above(2))), 0);
		}
		if (sunk && terrain.water(below)) {
			add(node, below, Move.WALK, 10, 0);
		}
		if (dig && node.move != Move.PILLAR && floor(p.below(2)) && !terrain.passable(below)) {
			double cost = clear(below);
			add(node, below, Move.DIG_DOWN, sum(cost, terrain.placed.contains(below) ? 6 : 30), 0);
		}
		if (node.pillars < scaffolds && !terrain.water(p) && !terrain.afloat(p) && !terrain.forbidden.test(p) && !terrain.noStack.test(p)) {
			double room = !terrain.occupied(p) ? 0 : dig && terrain.mayBreak(p) ? 10 : NO;
			add(node, p.above(), Move.PILLAR, sum(22, clearAbove, room, landslide(p.above(2)) > 0 ? BURIED : 0), 1);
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

	private void drop(Node node, BlockPos q, double body) {
		BlockPos land = q.below();
		double cost = sum(body, clear(land));
		for (int fall = 1; fall <= terrain.maxDrop && cost < NO; fall++) {
			if (fall > Terrain.SAFE_DROP && !terrain.soft) {
				cost += HURT;
			}
			if (terrain.water(land) || carries(land.below())) {
				// From high up nobody lands on the exact spot.
				if (!wary || fall <= Terrain.SAFE_DROP || !terrain.besideLava(land)) {
					add(node, land, Move.DROP, cost + WALK + 2 * fall, 0);
				}
				return;
			}
			land = land.below();
			if (!terrain.passable(land)) {
				if (terrain.water(land)) {
					add(node, land, Move.DROP, cost + WALK + 2 * fall, 0);
				}
				return;
			}
		}
	}

	private void diagonals(Node node) {
		BlockPos p = node.pos;
		for (int dx = -1; dx <= 1; dx += 2) {
			for (int dz = -1; dz <= 1; dz += 2) {
				BlockPos q = p.offset(dx, 0, dz);
				if (terrain.bounds.test(q) && carries(q.below()) && open(q) && open(p.offset(dx, 0, 0)) && open(p.offset(0, 0, dz))) {
					add(node, q, Move.DIAGONAL, WALK * 1.42, 0);
				}
			}
		}
	}

	private boolean open(BlockPos feet) {
		return terrain.passable(feet) && terrain.passable(feet.above());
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
		if (wary && terrain.besideLava(node.pos)) {
			total += LAVA_EDGE;
			if (total >= node.cost) {
				return;
			}
		}
		node.cost = total;
		node.parent = from;
		node.move = move;
		node.pillars = from.pillars + pillars;
		open.add(new Entry(node, total, total + left(node)));
	}

	/** The same as clear, but a door only has to be opened. */
	private double enter(BlockPos pos, Direction way) {
		if (!terrain.door(pos)) {
			return clear(pos);
		}
		return !terrain.through(pos, way) ? NO : terrain.shut(pos) ? DOOR : 0;
	}

	/** Ticks needed to make this block passable, or NO when it must not be broken. */
	private double clear(BlockPos pos) {
		if (terrain.passable(pos)) {
			return 0;
		}
		if (!dig || !terrain.mayBreak(pos)) {
			return NO;
		}
		BlockState state = terrain.state(pos);
		boolean ahead = terrain.digger != null && terrain.digger.ahead;
		return (ahead ? 1 : 6) + digTimes.computeIfAbsent(state.getBlock(), b -> {
			double hardness = Math.max(0, state.getDestroySpeed(terrain.level, pos));
			double full = hardness * (bag.canHarvest(state) ? 30 : 100) / bag.toolSpeed(state);
			return ahead ? Digger.each(full) : terrain.digger == null ? full : 0.7 * full;
		});
	}

	/** Gravel and sand that would come down on the player's head when this block over it is dug out. */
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

	/** Distance ignoring height. */
	static double flat(BlockPos a, BlockPos b) {
		return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
	}

	/** Get within some distance of a far away spot, at any height. */
	static Goal toward(BlockPos target, double distance) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return flat(pos, target) <= distance;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, flat(pos, target) - distance) * WALK;
			}

			@Override
			public double span(BlockPos pos) {
				return Math.max(0, flat(pos, target) - distance);
			}
		};
	}

	/** Get within some distance of a spot, counting height as well. */
	static Goal closer(BlockPos target, double distance) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.distSqr(target) <= distance * distance;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, Math.sqrt(pos.distSqr(target)) - distance) * WALK;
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
				return Math.abs(pos.getY() - y) * 6;
			}
		};
	}

	/** Get down to a height or lower, wherever that is. */
	static Goal below(int y) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.getY() <= y;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, pos.getY() - y) * 2;
			}
		};
	}

	/** Stand somewhere that can dig at least one of the targets. Plans a little closer than the real limit. */
	static Goal reach(Terrain terrain, Collection<BlockPos> targets) {
		return reach(terrain, targets, terrain.farHand());
	}

	/** far: from as far away as the server allows, or only from where a hand reaches. */
	static Goal reach(Terrain terrain, Collection<BlockPos> targets, boolean far) {
		List<BlockPos> list = List.copyOf(targets);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = eyeAt(pos);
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
					best = Math.min(best, distance(pos, target, far ? FAR_SLACK : 4));
				}
				return best;
			}
		};
	}

	/** From the eyes to the nearest point of a block, for a route that ends where it can dig that. Only for the digger, which needs no look at it. */
	static double planned(Terrain terrain) {
		return terrain.farHand() ? FAR_PLAN : 3.4;
	}

	/** Stand somewhere with all of the targets in reach of the digger, and none of them below the feet. What is in between doesn't count. */
	static Goal all(Terrain terrain, Collection<BlockPos> targets) {
		List<BlockPos> list = List.copyOf(targets);
		double range = planned(terrain);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = eyeAt(pos);
				for (BlockPos target : list) {
					if (Digger.distance(eye, target) >= range || target.getY() < pos.getY() && target.getX() == pos.getX() && target.getZ() == pos.getZ()) {
						return false;
					}
				}
				return true;
			}

			@Override
			public double estimate(BlockPos pos) {
				double most = 0;
				for (BlockPos target : list) {
					most = Math.max(most, distance(pos, target, terrain.farHand() ? FAR_SLACK : 4));
				}
				return most;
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
				return terrain.aimFrom(eyeAt(pos), block, face, terrain.planReach(), 0) != null;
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

	private record Spot(BlockPos cell, BlockPos block, Direction face, Vec3 middle) { }

	/** Stand somewhere that a block can be placed into at least one of these empty or liquid spaces. */
	static Goal fill(Terrain terrain, Collection<BlockPos> cells) {
		List<BlockPos> list = List.copyOf(cells);
		List<Spot> spots = new ArrayList<>();
		for (BlockPos cell : list) {
			for (Direction side : Direction.values()) {
				BlockPos block = cell.relative(side);
				if (terrain.supports(block)) {
					spots.add(new Spot(cell, block, side.getOpposite(), Vec3.atCenterOf(cell).relative(side, 0.5)));
				}
			}
		}
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = eyeAt(pos);
				for (Spot spot : spots) {
					Vec3 out = eye.subtract(spot.middle);
					boolean inFront = out.x * spot.face.getStepX() + out.y * spot.face.getStepY() + out.z * spot.face.getStepZ() > 0;
					boolean inside = pos.getX() == spot.cell.getX() && pos.getZ() == spot.cell.getZ();
					if (inFront && !inside && out.lengthSqr() < Mth.square(terrain.planReach() + 0.7) && terrain.aimFrom(eye, spot.block, spot.face, terrain.planReach(), 0) != null) {
						return true;
					}
				}
				return false;
			}

			@Override
			public double estimate(BlockPos pos) {
				double best = Double.MAX_VALUE;
				for (BlockPos cell : list) {
					best = Math.min(best, distance(pos, cell, terrain.planReach()));
				}
				return best;
			}
		};
	}

	/** Stand somewhere with at least one of these spaces this near, and not in it. */
	static Goal near(Collection<BlockPos> cells, double reach) {
		List<BlockPos> list = List.copyOf(cells);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				Vec3 eye = eyeAt(pos);
				for (BlockPos cell : list) {
					if (!cell.equals(pos) && !cell.equals(pos.above()) && new AABB(cell).distanceToSqr(eye) < reach * reach) {
						return true;
					}
				}
				return false;
			}

			@Override
			public double estimate(BlockPos pos) {
				double best = Double.MAX_VALUE;
				for (BlockPos cell : list) {
					best = Math.min(best, distance(pos, cell, 4));
				}
				return best;
			}
		};
	}

	/** Stand close enough to a bed to use it. */
	static Goal beside(Terrain terrain, BlockPos bed) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return Math.abs(pos.getX() - bed.getX()) <= 2 && Math.abs(pos.getZ() - bed.getZ()) <= 2
						&& Math.abs(pos.getY() - bed.getY()) <= 1 && terrain.aimFrom(eyeAt(pos), bed, null, 3.5, 0) != null;
			}

			@Override
			public double estimate(BlockPos pos) {
				return distance(pos, bed, 2);
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, bed, 2);
			}
		};
	}

	/** Stand right before a portal with a view of it, but not in it. cells: its lowest blocks. */
	static Goal before(Terrain terrain, Collection<BlockPos> cells) {
		List<BlockPos> list = List.copyOf(cells);
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				for (BlockPos cell : list) {
					int away = Math.abs(pos.getX() - cell.getX()) + Math.abs(pos.getZ() - cell.getZ());
					int up = cell.getY() - pos.getY();
					// The frame can stand on the ground instead of in it.
					if (away < 1 || away > 2 || up < 0 || up > 1 || terrain.state(pos).is(Blocks.NETHER_PORTAL)) {
						continue;
					}
					BlockHitResult hit = terrain.clip(eyeAt(pos), Vec3.atCenterOf(cell.above()));
					if (hit != null && terrain.state(hit.getBlockPos()).is(Blocks.NETHER_PORTAL)) {
						return true;
					}
				}
				return false;
			}

			@Override
			public double estimate(BlockPos pos) {
				double best = Double.MAX_VALUE;
				for (BlockPos cell : list) {
					best = Math.min(best, distance(pos, cell, 2));
				}
				return best;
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

	/** Stand anywhere in an area. */
	static Goal within(java.util.function.Predicate<BlockPos> area, BlockPos middle) {
		return new Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return area.test(pos);
			}

			@Override
			public double estimate(BlockPos pos) {
				return distance(pos, middle, 9);
			}

			@Override
			public double span(BlockPos pos) {
				return through(pos, middle, 9);
			}
		};
	}

	static Vec3 eyeAt(BlockPos feet) {
		return new Vec3(feet.getX() + 0.5, feet.getY() + 1.62, feet.getZ() + 0.5);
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
		} else if (terrain.digger == null || Digger.distance(eye, target) >= (plan ? FAR_PLAN : FAR_DIG) || !terrain.digger.can(target)) {
			// The attack key needs a look at it. Its middle can be seen from here once nothing is in between.
			if (away > (plan ? terrain.planReach() : terrain.player.blockInteractionRange() - 0.05)) {
				return !plan && away < FAR_EDGE && terrain.aimAt(target, null) != null;
			}
		}
		BlockHitResult hit = terrain.clip(eye, center);
		return hit == null || hit.getBlockPos().equals(target) || terrain.mayBreak(hit.getBlockPos());
	}
}
