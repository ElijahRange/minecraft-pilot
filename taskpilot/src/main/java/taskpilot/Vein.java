package taskpilot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

/** Ore blocks that touch each other, and the smallest box around them. */
record Vein(List<BlockPos> blocks, BlockPos low, BlockPos high) {
	private static final int MAX_SIZE = 64;
	/**
	 * How far to trust that the rest of the way is solid ground. Lower finds more shortcuts through caves but takes longer.
	 * At 0.7 routes came out 8% cheaper than at 1, for ten times the search, which is too much for long ways.
	 */
	private static final double TRUST_NEAR = 0.7;
	private static final double TRUST_FAR = 1;
	private static final double NEAR = 1500;
	private static final double FAR = 4000;

	/** What digging through solid ground costs with the tools at hand, in the ticks that PathSearch counts in. ore: one block of ore, with all that goes with it. */
	record Effort(double stone, double deepslate, double ore) {
		private static final double WALK = 4.6;
		private static final double ORE = 24;
		/** A block of a tunnel through deepslate with a very good pickaxe and the attack key. NEAR and FAR are meant for that. */
		private static final double USUAL = 22;

		static Effort with(Terrain terrain, Bag bag) {
			if (terrain.nether()) {
				double netherrack = block(terrain, 0.4 * 30 / bag.toolSpeed(Blocks.NETHERRACK.defaultBlockState()));
				return new Effort(netherrack, netherrack, ore(terrain, netherrack));
			}
			double deepslate = block(terrain, 3 * 30 / bag.toolSpeed(Blocks.DEEPSLATE.defaultBlockState()));
			return new Effort(block(terrain, 1.5 * 30 / bag.toolSpeed(Blocks.STONE.defaultBlockState())), deepslate, ore(terrain, deepslate));
		}

		private static double block(Terrain terrain, double full) {
			return terrain.digger != null && terrain.digger.ahead ? 1 + Digger.each(full) : 6 + full;
		}

		private static double ore(Terrain terrain, double block) {
			return terrain.digger != null && terrain.digger.ahead ? Math.min(ORE, 2 + 2 * block) : ORE;
		}

		/** Cheaper blocks don't make a search any shorter, so near and far are a matter of distance. */
		double scale() {
			return Math.min(1, (WALK + 2 * deepslate) / USUAL);
		}

		/** Steps can't go diagonally through solid ground. A step that also goes up or down takes three blocks instead of two. */
		double travel(int flat, int vertical, int y) {
			double block = y < 0 ? deepslate : stone;
			int sloped = Math.min(flat, vertical);
			return flat * (WALK + 2 * block) + sloped * (block + 3) + (vertical - sloped) * (WALK + 3 + 3 * block);
		}
	}

	static Vein of(List<BlockPos> blocks) {
		BlockPos low = blocks.getFirst();
		BlockPos high = low;
		for (BlockPos pos : blocks) {
			low = new BlockPos(Math.min(low.getX(), pos.getX()), Math.min(low.getY(), pos.getY()), Math.min(low.getZ(), pos.getZ()));
			high = new BlockPos(Math.max(high.getX(), pos.getX()), Math.max(high.getY(), pos.getY()), Math.max(high.getZ(), pos.getZ()));
		}
		return new Vein(blocks, low, high);
	}

	/** Every block connected to this one, corners included. Adds them to seen. */
	static Vein around(BlockPos first, Set<BlockPos> seen, Predicate<BlockPos> ore) {
		List<BlockPos> blocks = new ArrayList<>();
		ArrayDeque<BlockPos> next = new ArrayDeque<>();
		seen.add(first);
		next.add(first);
		while (!next.isEmpty() && blocks.size() < MAX_SIZE) {
			BlockPos pos = next.poll();
			blocks.add(pos);
			for (BlockPos side : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
				if (!seen.contains(side) && ore.test(side)) {
					seen.add(side.immutable());
					next.add(side.immutable());
				}
			}
		}
		return of(List.copyOf(blocks));
	}

	int size() {
		return blocks.size();
	}

	double effortFrom(BlockPos pos, Effort effort) {
		return effortBetween(pos, pos, effort);
	}

	double effortFrom(Vein other, Effort effort) {
		return effortBetween(other.low, other.high, effort);
	}

	private double effortBetween(BlockPos fromLow, BlockPos fromHigh, Effort effort) {
		int flat = gap(fromLow.getX(), fromHigh.getX(), low.getX(), high.getX()) + gap(fromLow.getZ(), fromHigh.getZ(), low.getZ(), high.getZ());
		// Standing beside ore is enough, from one below its level to two above.
		int vertical = Math.max(0, Math.max(fromLow.getY() - high.getY() - 1, low.getY() - 2 - fromHigh.getY()));
		return effort.travel(Math.max(0, flat - 1), vertical, high.getY());
	}

	private static int gap(int fromLow, int fromHigh, int low, int high) {
		return Math.max(0, Math.max(low - fromHigh, fromLow - high));
	}

	/** Close enough that what drops from the ore lands within a step. */
	static boolean beside(BlockPos feet, BlockPos ore) {
		int flat = Math.abs(ore.getX() - feet.getX()) + Math.abs(ore.getZ() - feet.getZ());
		int up = ore.getY() - feet.getY();
		return flat == 1 ? up >= -1 && up <= 2 : flat == 0 && up == 2;
	}

	/** Stand beside any block of this vein, coming from some spot. */
	PathSearch.Goal goal(Effort effort, BlockPos from) {
		double far = Math.clamp((effortFrom(from, effort) / effort.scale() - NEAR) / (FAR - NEAR), 0, 1);
		return goal(effort, TRUST_NEAR + far * (TRUST_FAR - TRUST_NEAR));
	}

	/** Expects mostly solid ground on the way, so the search heads for the vein. */
	PathSearch.Goal goal(Effort effort, double trust) {
		return new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				if (effortFrom(pos, effort) > 0) {
					return false;
				}
				for (BlockPos ore : blocks) {
					if (beside(pos, ore)) {
						return true;
					}
				}
				return false;
			}

			@Override
			public double estimate(BlockPos pos) {
				return trust * effortFrom(pos, effort);
			}
		};
	}
}
