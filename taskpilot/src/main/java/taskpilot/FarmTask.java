package taskpilot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/** Builds a watered crop field around the player: clear, level, add water, till, plant. */
final class FarmTask extends Task {
	/** Crop name to the item that plants it. */
	static final Map<String, String> SEEDS = Map.of("wheat", "wheat_seeds", "carrots", "carrot", "potatoes", "potato",
			"beetroots", "beetroot_seeds");
	private static final Set<String> SOIL = Set.of("dirt", "grass_block", "farmland", "dirt_path");
	private static final int CLEAR_HEIGHT = 3;

	private enum Stage { CLEAR, LEVEL, WATER, TILL, PLANT }

	private final String crop;
	private final Predicate<ItemStack> seed;
	private final List<BlockPos> cells = new ArrayList<>();
	private final Set<BlockPos> skipped = new HashSet<>();
	private final BlockPos water;
	private Stage stage = Stage.CLEAR;
	private int stageTicks;
	private int cellTicks;
	private BlockPos lastCell;

	FarmTask(Pilot pilot, int width, int length, String crop) {
		super(pilot);
		this.crop = crop;
		String seedId = SEEDS.get(crop);
		this.seed = s -> Bag.id(s).equals(seedId);
		BlockPos corner = terrain.feet().below().offset(-(width / 2), 0, -(length / 2));
		for (int x = 0; x < width; x++) {
			for (int z = 0; z < length; z++) {
				cells.add(corner.offset(x, 0, z));
			}
		}
		this.water = corner.offset(width / 2, 0, length / 2);
	}

	private static boolean hoe(ItemStack stack) {
		return Bag.id(stack).endsWith("_hoe");
	}

	private static boolean bucket(ItemStack stack) {
		return Bag.id(stack).equals("water_bucket");
	}

	private static boolean dirt(ItemStack stack) {
		return Bag.id(stack).equals("dirt");
	}

	private boolean soil(BlockPos pos) {
		return SOIL.contains(Terrain.id(terrain.state(pos)));
	}

	private boolean watered() {
		return terrain.water(water);
	}

	@Override
	String check() {
		if (!terrain.player.onGround()) {
			return "Stand on the ground where you want the middle of the farm.";
		}
		int holes = 0;
		for (BlockPos cell : cells) {
			for (int h = 1; h <= CLEAR_HEIGHT; h++) {
				BlockPos above = cell.above(h);
				if (!terrain.state(above).isAir() && !terrain.mayBreak(above)) {
					return "Something is in the way at " + above.toShortString() + " (" + Terrain.id(terrain.state(above)) + "). Pick a clearer spot.";
				}
			}
			if (cell.equals(water) && watered()) {
				continue;
			}
			if (terrain.liquid(cell)) {
				return "There is water or lava at " + cell.toShortString() + ". Pick a drier spot.";
			}
			if (!soil(cell)) {
				if (!terrain.state(cell).isAir() && !terrain.mayBreak(cell)) {
					return "I won't replace the " + Terrain.id(terrain.state(cell)) + " at " + cell.toShortString() + ".";
				}
				holes++;
			}
			if (!terrain.floor(cell.below())) {
				return "The ground is too uneven at " + cell.toShortString() + ". Pick a flatter spot.";
			}
		}
		List<String> missing = new ArrayList<>();
		if (bag.count(FarmTask::hoe) == 0) {
			missing.add("a hoe");
		}
		if (!watered() && bag.count(FarmTask::bucket) == 0) {
			missing.add("a water bucket");
		}
		if (bag.count(seed) == 0) {
			missing.add(SEEDS.get(crop).replace('_', ' '));
		}
		if (bag.count(FarmTask::dirt) < holes) {
			missing.add(holes + " dirt to level the ground");
		}
		return missing.isEmpty() ? null : "You still need " + String.join(", ", missing) + ".";
	}

	@Override
	String status() {
		return "Farm: " + switch (stage) {
			case CLEAR -> "clearing";
			case LEVEL -> "levelling";
			case WATER -> "adding water";
			case TILL -> "tilling";
			case PLANT -> "planting";
		} + " (" + (cells.size() - remaining().size()) + "/" + cells.size() + ")";
	}

	private boolean needsWork(BlockPos cell) {
		if (skipped.contains(cell)) {
			return false;
		}
		boolean isWater = cell.equals(water);
		return switch (stage) {
			case CLEAR -> blockedAbove(cell) != null;
			case LEVEL -> !isWater && !soil(cell);
			case WATER -> isWater && !watered();
			case TILL -> !isWater && !Terrain.id(terrain.state(cell)).equals("farmland");
			case PLANT -> !isWater && !planted(cell);
		};
	}

	private boolean planted(BlockPos cell) {
		return !terrain.state(cell.above()).isAir();
	}

	private BlockPos blockedAbove(BlockPos cell) {
		for (int h = CLEAR_HEIGHT; h >= 1; h--) {
			if (!terrain.state(cell.above(h)).isAir()) {
				return cell.above(h);
			}
		}
		return null;
	}

	private List<BlockPos> remaining() {
		return cells.stream().filter(this::needsWork).toList();
	}

	@Override
	void tick() {
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED && lastCell != null) {
				skipped.add(lastCell);
			}
			return;
		}
		if (++stageTicks < 5) {
			return;
		}
		List<BlockPos> todo = remaining();
		if (stage == Stage.PLANT && !todo.isEmpty() && bag.count(seed) == 0) {
			finish("Farm built. Ran out of seeds with " + todo.size() + " spots left to plant.");
			return;
		}
		if (todo.isEmpty()) {
			nextStage();
			return;
		}
		BlockPos cell = lastCell != null && todo.contains(lastCell) ? lastCell : nearest(todo);
		if (!cell.equals(lastCell)) {
			lastCell = cell;
			cellTicks = 0;
		}
		if (++cellTicks > 300) {
			skipped.add(cell);
			return;
		}
		if (work(cell) == Hands.Result.FAILED) {
			if (!approach(cell, position(cell), false, null)) {
				skipped.add(cell);
			}
		}
	}

	/** Where to stand for the next piece of work on a cell. */
	private PathSearch.Goal position(BlockPos cell) {
		return switch (stage) {
			case CLEAR -> PathSearch.see(terrain, blockedAbove(cell), null, false);
			case TILL, PLANT -> PathSearch.see(terrain, cell, Direction.UP, false);
			case LEVEL, WATER -> terrain.state(cell).canBeReplaced()
					? PathSearch.see(terrain, cell.below(), Direction.UP, true)
					: PathSearch.see(terrain, cell, null, true);
		};
	}

	private Hands.Result work(BlockPos cell) {
		return switch (stage) {
			case CLEAR -> hands.dig(blockedAbove(cell));
			case LEVEL -> level(cell);
			case WATER -> addWater(cell);
			case TILL -> hands.useOn(cell, Direction.UP, FarmTask::hoe);
			case PLANT -> hands.useOn(cell, Direction.UP, seed);
		};
	}

	private boolean standingOver(BlockPos cell) {
		return terrain.player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(cell).expandTowards(0, 1, 0));
	}

	private Hands.Result level(BlockPos cell) {
		BlockState state = terrain.state(cell);
		if (!state.canBeReplaced()) {
			return hands.dig(cell);
		}
		if (standingOver(cell)) {
			return Hands.Result.FAILED;
		}
		return hands.useOn(cell.below(), Direction.UP, FarmTask::dirt);
	}

	private Hands.Result addWater(BlockPos cell) {
		if (standingOver(cell)) {
			return Hands.Result.FAILED;
		}
		if (!terrain.state(cell).canBeReplaced()) {
			return hands.dig(cell);
		}
		return hands.useOn(cell.below(), Direction.UP, FarmTask::bucket);
	}

	private void nextStage() {
		stageTicks = 0;
		lastCell = null;
		skipped.clear();
		if (stage == Stage.WATER && !watered()) {
			finish("Could not place the water, so I stopped before tilling.");
			return;
		}
		if (stage == Stage.PLANT) {
			long missed = cells.stream().filter(c -> !c.equals(water) && !planted(c)).count();
			finish("Done: built a " + crop + " farm" + (missed == 0 ? "." : ", but could not finish " + missed + " spots."));
			return;
		}
		stage = Stage.values()[stage.ordinal() + 1];
	}
}
