package schematicpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;

/**
 * Rails bend towards their neighbours when one is laid, so the order decides which way they end up. This repeats the
 * game's own rules (RailState) without changing the world, to find out beforehand.
 */
final class Rails {
	private final Terrain terrain;
	private final Blueprint plan;
	/** What would be different from the world. */
	private final Map<BlockPos, BlockState> changes = new HashMap<>();

	private Rails(Terrain terrain, Blueprint plan) {
		this.terrain = terrain;
		this.plan = plan;
	}

	/** One rail with the positions it leads to. */
	private final class Track {
		final BlockPos pos;
		final List<BlockPos> ends;

		Track(BlockPos pos) {
			this.pos = pos;
			this.ends = new ArrayList<>(ends(pos, shape(state(pos))));
		}

		boolean leadsTo(BlockPos other) {
			return ends.stream().anyMatch(e -> e.getX() == other.getX() && e.getZ() == other.getZ());
		}

		/** Keeps only the ends that another rail leads back to. */
		void settle() {
			List<BlockPos> real = new ArrayList<>();
			for (BlockPos end : ends) {
				Track other = track(end);
				if (other != null && other.leadsTo(pos)) {
					real.add(other.pos);
				}
			}
			ends.clear();
			ends.addAll(real);
		}

		boolean takes(Track other) {
			return leadsTo(other.pos) || ends.size() != 2;
		}
	}

	static boolean is(BlockState state) {
		return state.getBlock() instanceof BaseRailBlock;
	}

	static RailShape shape(BlockState state) {
		return state.getValue(((BaseRailBlock) state.getBlock()).getShapeProperty());
	}

	private static BlockState bent(BlockState state, RailShape shape) {
		return state.setValue(((BaseRailBlock) state.getBlock()).getShapeProperty(), shape);
	}

	private static List<BlockPos> ends(BlockPos pos, RailShape shape) {
		return switch (shape) {
			case NORTH_SOUTH -> List.of(pos.north(), pos.south());
			case EAST_WEST -> List.of(pos.west(), pos.east());
			case ASCENDING_EAST -> List.of(pos.west(), pos.east().above());
			case ASCENDING_WEST -> List.of(pos.west().above(), pos.east());
			case ASCENDING_NORTH -> List.of(pos.north().above(), pos.south());
			case ASCENDING_SOUTH -> List.of(pos.north(), pos.south().above());
			case SOUTH_EAST -> List.of(pos.east(), pos.south());
			case SOUTH_WEST -> List.of(pos.west(), pos.south());
			case NORTH_WEST -> List.of(pos.west(), pos.north());
			case NORTH_EAST -> List.of(pos.east(), pos.north());
		};
	}

	/** Which way to look while laying a rail that ends up like this. */
	static RailShape straight(RailShape shape) {
		return switch (shape) {
			case EAST_WEST, ASCENDING_EAST, ASCENDING_WEST -> RailShape.EAST_WEST;
			default -> RailShape.NORTH_SOUTH;
		};
	}

	static boolean curve(RailShape shape) {
		return switch (shape) {
			case SOUTH_EAST, SOUTH_WEST, NORTH_WEST, NORTH_EAST -> true;
			default -> false;
		};
	}

	private BlockState state(BlockPos pos) {
		BlockState changed = changes.get(pos);
		return changed != null ? changed : terrain.state(pos);
	}

	private Track track(BlockPos pos) {
		for (BlockPos at : new BlockPos[] {pos, pos.above(), pos.below()}) {
			if (is(state(at))) {
				return new Track(at.immutable());
			}
		}
		return null;
	}

	/** The game's choice of shape. sides: whether there is something to join to the north, south, west and east. */
	private RailShape choose(BlockPos pos, boolean[] sides, boolean flat, RailShape otherwise, boolean powered, boolean laying) {
		boolean n = sides[0];
		boolean s = sides[1];
		boolean w = sides[2];
		boolean e = sides[3];
		RailShape shape = null;
		if (laying) {
			shape = (n || s) && !(w || e) ? RailShape.NORTH_SOUTH : (w || e) && !(n || s) ? RailShape.EAST_WEST : null;
		} else {
			shape = w || e ? RailShape.EAST_WEST : n || s ? RailShape.NORTH_SOUTH : null;
		}
		if (!flat) {
			shape = s && e && !n && !w ? RailShape.SOUTH_EAST : s && w && !n && !e ? RailShape.SOUTH_WEST
					: n && w && !s && !e ? RailShape.NORTH_WEST : n && e && !s && !w ? RailShape.NORTH_EAST : shape;
		}
		if (shape == null && laying) {
			if (!(n || s || w || e)) {
				return otherwise;
			}
			shape = otherwise;
			if (!flat) {
				RailShape[] order = powered ? new RailShape[] {RailShape.NORTH_WEST, RailShape.NORTH_EAST, RailShape.SOUTH_WEST, RailShape.SOUTH_EAST}
						: new RailShape[] {RailShape.SOUTH_EAST, RailShape.SOUTH_WEST, RailShape.NORTH_EAST, RailShape.NORTH_WEST};
				for (RailShape corner : order) {
					boolean fits = switch (corner) {
						case SOUTH_EAST -> s && e;
						case SOUTH_WEST -> s && w;
						case NORTH_EAST -> n && e;
						default -> n && w;
					};
					if (fits) {
						shape = corner;
						break;
					}
				}
			}
		}
		if (shape == RailShape.NORTH_SOUTH) {
			shape = is(state(pos.south().above())) ? RailShape.ASCENDING_SOUTH : is(state(pos.north().above())) ? RailShape.ASCENDING_NORTH : shape;
		} else if (shape == RailShape.EAST_WEST) {
			shape = is(state(pos.west().above())) ? RailShape.ASCENDING_WEST : is(state(pos.east().above())) ? RailShape.ASCENDING_EAST : shape;
		}
		return shape == null ? RailShape.NORTH_SOUTH : shape;
	}

	private void lay(BlockPos pos, BlockState rail) {
		changes.put(pos, rail);
		Track own = new Track(pos);
		boolean flat = ((BaseRailBlock) rail.getBlock()).isStraight();
		BlockPos[] around = {pos.north(), pos.south(), pos.west(), pos.east()};
		boolean[] sides = new boolean[4];
		for (int i = 0; i < 4; i++) {
			Track other = track(around[i]);
			if (other != null) {
				other.settle();
				sides[i] = other.takes(own);
			}
		}
		RailShape shape = choose(pos, sides, flat, shape(rail), terrain.level.hasNeighborSignal(pos), true);
		changes.put(pos, bent(rail, shape));
		own = new Track(pos);
		for (BlockPos end : List.copyOf(own.ends)) {
			Track other = track(end);
			if (other == null) {
				continue;
			}
			other.settle();
			if (other.takes(own)) {
				other.ends.add(pos);
				BlockPos at = other.pos;
				boolean[] joined = {other.leadsTo(at.north()), other.leadsTo(at.south()), other.leadsTo(at.west()), other.leadsTo(at.east())};
				BlockState old = state(at);
				changes.put(at, bent(old, choose(at, joined, ((BaseRailBlock) old.getBlock()).isStraight(), null, false, false)));
			}
		}
	}

	/** Every rail that would change stays free to become what the schematic wants: it is joined to nothing else. */
	private boolean good() {
		for (BlockPos pos : changes.keySet()) {
			BlockState want = plan.want(pos);
			if (want == null || !is(want) || !is(state(pos))) {
				continue;
			}
			if (joinedWrong(pos, want)) {
				return false;
			}
		}
		return true;
	}

	private boolean joinedWrong(BlockPos pos, BlockState want) {
		Track track = new Track(pos);
		track.settle();
		List<BlockPos> wanted = ends(pos, shape(want));
		return track.ends.stream().anyMatch(end -> plan.want(end) != null && wanted.stream().noneMatch(w -> w.getX() == end.getX() && w.getZ() == end.getZ()));
	}

	/** The rails that this one joins in the drawing. */
	private static List<BlockPos> partners(Blueprint plan, BlockPos pos) {
		List<BlockPos> partners = new ArrayList<>();
		for (BlockPos end : ends(pos, shape(plan.want(pos)))) {
			for (BlockPos at : new BlockPos[] {end, end.above(), end.below()}) {
				BlockState want = plan.want(at);
				if (want != null && is(want) && ends(at, shape(want)).stream().anyMatch(e -> e.getX() == pos.getX() && e.getZ() == pos.getZ())) {
					partners.add(at.immutable());
					break;
				}
			}
		}
		return partners;
	}

	/** Every rail that hangs together with this one in the drawing, this one included. */
	static Set<BlockPos> track(Blueprint plan, BlockPos pos) {
		Set<BlockPos> track = new HashSet<>(List.of(pos));
		ArrayDeque<BlockPos> queue = new ArrayDeque<>(track);
		while (!queue.isEmpty()) {
			for (BlockPos next : partners(plan, queue.poll())) {
				if (track.add(next)) {
					queue.add(next);
				}
			}
		}
		return track;
	}

	/** Whether a rail that this one belongs to is there already. */
	static boolean joins(Terrain terrain, Blueprint plan, BlockPos pos) {
		return partners(plan, pos).stream().anyMatch(p -> is(terrain.state(p)));
	}

	/** All rails of the drawing right next to this one, a step up or down included. */
	static List<BlockPos> beside(Blueprint plan, BlockPos pos) {
		List<BlockPos> beside = new ArrayList<>();
		for (Direction side : Direction.Plane.HORIZONTAL) {
			for (int y = -1; y <= 1; y++) {
				BlockPos at = pos.relative(side).above(y);
				if (plan.want(at) != null && is(plan.want(at))) {
					beside.add(at);
				}
			}
		}
		return beside;
	}

	/** Whether laying this rail now leaves every rail able to end up as drawn. */
	static boolean fits(Terrain terrain, Blueprint plan, BlockPos pos, BlockState want) {
		Rails rails = new Rails(terrain, plan);
		rails.lay(pos, bent(want, straight(shape(want))));
		return rails.good();
	}

	/** Whether taking a crooked rail out and laying it again would put it right. */
	static boolean relay(Terrain terrain, Blueprint plan, BlockPos pos, BlockState want) {
		if (shape(terrain.state(pos)) == shape(want)) {
			return false;
		}
		Rails rails = new Rails(terrain, plan);
		rails.changes.put(pos, Blocks.AIR.defaultBlockState());
		rails.lay(pos, bent(want, straight(shape(want))));
		return shape(rails.state(pos)) == shape(want) && rails.good();
	}

	/**
	 * Two tracks that end side by side would join up. Extra rails at the ends of the one that is there keep it as it is
	 * while the other is laid. Returns where to put the first of them, or null when that does not help.
	 */
	static BlockPos stopper(Terrain terrain, Blueprint plan, BlockPos pos, BlockState want) {
		Map<BlockPos, RailShape> free = new LinkedHashMap<>();
		for (Direction side : Direction.Plane.HORIZONTAL) {
			Track beside = new Rails(terrain, plan).track(pos.relative(side));
			if (beside == null || plan.want(beside.pos) == null || !is(plan.want(beside.pos))) {
				continue;
			}
			for (BlockPos end : ends(beside.pos, shape(plan.want(beside.pos)))) {
				if (terrain.state(end).isAir() && !plan.wantsBlock(end) && want.getBlock().defaultBlockState().canSurvive(terrain.level, end)) {
					free.put(end, end.getX() == beside.pos.getX() ? RailShape.NORTH_SOUTH : RailShape.EAST_WEST);
				}
			}
		}
		List<BlockPos> ends = List.copyOf(free.keySet());
		// As few as possible: first every single one, then every pair and so on.
		for (int size = 1; size <= Math.min(4, ends.size()); size++) {
			for (int set = 1; set < 1 << ends.size(); set++) {
				if (Integer.bitCount(set) != size) {
					continue;
				}
				Rails rails = new Rails(terrain, plan);
				for (int i = 0; i < ends.size(); i++) {
					if ((set >> i & 1) == 1) {
						rails.lay(ends.get(i), bent(Blocks.RAIL.defaultBlockState(), free.get(ends.get(i))));
					}
				}
				rails.lay(pos, bent(want, straight(shape(want))));
				if (rails.good()) {
					return ends.get(Integer.numberOfTrailingZeros(set));
				}
			}
		}
		return null;
	}
}
