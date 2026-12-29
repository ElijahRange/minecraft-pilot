package schematicpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Still water with two more beside it turns into a source by itself, as long as there is something solid below. So a pool of
 * hundreds only takes a few dozen buckets in the right places, and the rest is a matter of waiting.
 */
final class Pools {
	/** Too small to be worth a plan. */
	private static final int SMALL = 4;

	/** seeds: where the buckets go. rest: what fills up once they are there. */
	static final class Pool {
		final Set<BlockPos> seeds = new HashSet<>();
		final Set<BlockPos> rest = new HashSet<>();
		/** Two close together that make water between them which comes back for ever. Until then there is nothing to fill a bucket with. */
		final Set<BlockPos> first = new HashSet<>();
		/** Where that is, once it is there. */
		BlockPos spring;
		/** Since when nothing more has filled up, or -1. */
		int since = -1;
		int open = Integer.MAX_VALUE;
		/** It did not work out here. Every one of them gets a bucket. */
		boolean leaks;
	}

	private final Map<BlockPos, Pool> pools = new HashMap<>();
	/** Each of them once. Asked for every one of thousands of cells in every tick, going through the map took most of the tick. */
	private final List<Pool> all = new ArrayList<>();
	/** The one that gets the first water. */
	private Pool opening;

	Pools(Blueprint plan, BlockGetter level) {
		Set<Integer> water = new HashSet<>();
		for (int i = 0; i < plan.volume(); i++) {
			BlockState want = plan.at(i);
			if (want != null && want.getBlock() instanceof LiquidBlock && Rules.water(want) && firm(plan, level, plan.pos(i))) {
				water.add(i);
			}
		}
		Set<Integer> known = new HashSet<>();
		for (int first : List.copyOf(water)) {
			if (!known.add(first)) {
				continue;
			}
			List<Integer> cells = new ArrayList<>(List.of(first));
			for (int i = 0; i < cells.size(); i++) {
				for (int next : beside(plan, cells.get(i))) {
					if (water.contains(next) && known.add(next)) {
						cells.add(next);
					}
				}
			}
			if (cells.size() >= SMALL) {
				Pool pool = plan(plan, cells);
				pool.seeds.forEach(p -> pools.put(p, pool));
				pool.rest.forEach(p -> pools.put(p, pool));
				all.add(pool);
			}
		}
	}

	/** What water has to stand on, or it runs off instead of staying. */
	@SuppressWarnings("deprecation")
	private static boolean firm(Blueprint plan, BlockGetter level, BlockPos pos) {
		BlockState below = plan.want(pos.below());
		below = below == null ? level.getBlockState(pos.below()) : below;
		return below.isSolid() || Rules.water(below);
	}

	private static int[] beside(Blueprint plan, int cell) {
		int x = cell % plan.sizeX;
		int z = cell / plan.sizeX % plan.sizeZ;
		return java.util.stream.IntStream.of(x > 0 ? cell - 1 : -1, x < plan.sizeX - 1 ? cell + 1 : -1, z > 0 ? cell - plan.sizeX : -1, z < plan.sizeZ - 1 ? cell + plan.sizeX : -1)
				.filter(i -> i >= 0).toArray();
	}

	/** One bucket after the other, each where the most fills up with it. */
	private static Pool plan(Blueprint plan, List<Integer> cells) {
		Map<Integer, Integer> number = new HashMap<>();
		cells.forEach(c -> number.put(c, number.size()));
		int count = cells.size();
		int[][] beside = new int[count][];
		for (int i = 0; i < count; i++) {
			beside[i] = java.util.Arrays.stream(beside(plan, cells.get(i))).filter(number::containsKey).map(number::get).toArray();
		}
		// How many sources each one has beside it. 9 for those that are one themselves.
		int[] full = new int[count];
		Set<Integer> edge = new HashSet<>();
		Pool pool = new Pool();
		int left = count;
		while (left > 0) {
			int best = -1;
			int most = 0;
			for (int i : edge) {
				if (full[i] < 9) {
					int gain = fill(full.clone(), beside, i).size();
					if (gain > most || gain == most && i < best) {
						best = i;
						most = gain;
					}
				}
			}
			for (int i = 0; best < 0 && i < count; i++) {
				best = full[i] < 9 ? i : -1;
			}
			pool.seeds.add(plan.pos(cells.get(best)));
			if (pool.first.size() < 2) {
				pool.first.add(plan.pos(cells.get(best)));
			}
			List<Integer> filled = fill(full, beside, best);
			left -= filled.size();
			for (int i : filled) {
				// Two steps from water: one in between still fills up.
				for (int next : beside[i]) {
					edge.add(next);
					for (int after : beside[next]) {
						edge.add(after);
					}
				}
			}
			edge.removeIf(i -> full[i] >= 9);
		}
		cells.stream().map(plan::pos).filter(p -> !pool.seeds.contains(p)).forEach(pool.rest::add);
		return pool;
	}

	/** Puts water into one of them, and says which ones are full because of it. */
	private static List<Integer> fill(int[] full, int[][] beside, int from) {
		List<Integer> filled = new ArrayList<>();
		ArrayDeque<Integer> queue = new ArrayDeque<>(List.of(from));
		full[from] = 9;
		while (!queue.isEmpty()) {
			int at = queue.poll();
			filled.add(at);
			for (int next : beside[at]) {
				if (full[next] < 9 && ++full[next] >= 2) {
					full[next] = 9;
					queue.add(next);
				}
			}
		}
		return filled;
	}

	int seeds() {
		return (int) pools.entrySet().stream().filter(e -> e.getValue().seeds.contains(e.getKey())).count();
	}

	int size() {
		return pools.size();
	}

	/** Call it now and then. source: whether there is still water at a place. */
	void look(java.util.function.Predicate<BlockPos> loaded, java.util.function.Predicate<BlockPos> source, BlockPos feet) {
		for (Pool pool : all) {
			if (pool.spring != null && loaded.test(pool.spring) && !source.test(pool.spring)) {
				// A bucket was filled there a moment ago, or somebody has drained it.
				Pilot.debug("the spring at " + pool.spring.toShortString() + " is gone");
				pool.spring = null;
			}
			if (pool.spring == null && !pool.leaks) {
				pool.spring = java.util.stream.Stream.concat(pool.rest.stream(), pool.seeds.stream()).filter(source)
						.filter(p -> net.minecraft.core.Direction.Plane.HORIZONTAL.stream().filter(side -> source.test(p.relative(side))).count() >= 2).findFirst().orElse(null);
				if (pool.spring != null) {
					Pilot.debug("a spring at " + pool.spring.toShortString() + ", the pool began with " + pool.first);
				}
			}
		}
		if (opening == null || opening.leaks) {
			opening = all.stream().filter(pool -> !pool.leaks).min(java.util.Comparator.comparingDouble(pool -> pool.first.iterator().next().distSqr(feet))).orElse(null);
		}
	}

	private boolean begun() {
		return opening == null || all.stream().anyMatch(pool -> pool.spring != null);
	}

	/** The nearest place where a bucket can be filled again and again, or null. */
	BlockPos spring(BlockPos feet) {
		return all.stream().map(pool -> pool.spring).filter(java.util.Objects::nonNull).min(java.util.Comparator.comparingDouble(p -> p.distSqr(feet))).orElse(null);
	}

	/** Leave this one alone for now: it fills up by itself sooner or later, or the water is needed somewhere else first. */
	boolean fills(BlockPos pos) {
		if (!begun()) {
			return !opening.first.contains(pos);
		}
		Pool pool = pools.get(pos);
		return pool != null && !pool.leaks && (pool.rest.contains(pos) || pool.spring == null && !pool.first.contains(pos));
	}

	/**
	 * Looks after the pools whose buckets are all in place. Returns true while one of them is still filling up.
	 *
	 * @param open whether there is no still water at a place yet
	 * @param given whether a bucket still belongs there and can be put there
	 */
	boolean filling(java.util.function.Predicate<BlockPos> open, java.util.function.Predicate<BlockPos> given, int age, int patience) {
		boolean busy = false;
		for (Pool pool : all) {
			if (pool.leaks || !begun() && pool != opening || (pool.spring == null ? pool.first : pool.seeds).stream().anyMatch(given)) {
				continue;
			}
			int left = (int) pool.rest.stream().filter(open).count() + (pool.spring == null ? pool.seeds.size() : 0);
			if (left == 0) {
				pool.open = Integer.MAX_VALUE;
				pool.since = -1;
				continue;
			}
			if (left < pool.open || pool.since < 0) {
				pool.open = left;
				pool.since = age;
			}
			if (age - pool.since > patience) {
				Pilot.debug("a pool does not fill up by itself, " + left + " to go");
				pool.leaks = true;
			} else {
				busy = true;
			}
		}
		return busy;
	}
}
