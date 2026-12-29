package taskpilot;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Picks every ripe crop nearby and plants it again. */
final class HarvestTask extends Task {
	private static final int RADIUS = 24;
	private static final int PLANT_LIMIT = 60;

	private final Set<BlockPos> skipped = new HashSet<>();
	/** Harvested spots that still need planting, with the item that plants them. */
	private final Map<BlockPos, String> bare = new HashMap<>();
	private BlockPos target;
	private boolean planting;
	private int harvested;
	private int timer;

	HarvestTask(Pilot pilot) {
		super(pilot);
	}

	@Override
	java.util.function.Predicate<BlockPos> breakable() {
		return this::ripe;
	}

	private boolean ripe(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return state.getBlock() instanceof CropBlock crop && crop.isMaxAge(state) && FarmTask.SEEDS.containsKey(Terrain.id(state));
	}

	private boolean hasSeed(String seed) {
		return bag.count(s -> Bag.id(s).equals(seed)) > 0;
	}

	private static boolean produce(ItemStack stack) {
		String id = Bag.id(stack);
		return FarmTask.SEEDS.containsValue(id) || id.equals("wheat") || id.equals("beetroot");
	}

	@Override
	String status() {
		return "Harvesting: " + harvested + " crops";
	}

	@Override
	void tick() {
		if (target != null) {
			if (walker.active()) {
				if (walker.tick() == Hands.Result.FAILED) {
					skip();
				}
			} else if (planting) {
				plant();
			} else {
				harvest();
			}
			return;
		}
		if (bag.full()) {
			finish("Inventory is full. Harvested " + harvested + " crops.");
			return;
		}
		if (choose(ripeCrops(), false) || collect(HarvestTask::produce, RADIUS)) {
			return;
		}
		bare.entrySet().removeIf(e -> !terrain.state(e.getKey()).isAir() || !hasSeed(e.getValue()));
		if (!choose(bare.keySet(), true)) {
			finish(harvested == 0 ? "No ripe crops within " + RADIUS + " blocks." : "Done: harvested " + harvested + " crops.");
		}
	}

	private boolean choose(Iterable<BlockPos> positions, boolean toPlant) {
		target = nearest(positions);
		planting = toPlant;
		timer = 0;
		if (target == null) {
			return false;
		}
		walker.cancel();
		return true;
	}

	private void skip() {
		skipped.add(target);
		bare.remove(target);
		target = null;
	}

	private List<BlockPos> ripeCrops() {
		BlockPos feet = terrain.feet();
		List<BlockPos> ripe = new ArrayList<>();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-RADIUS, -4, -RADIUS), feet.offset(RADIUS, 4, RADIUS))) {
			if (ripe(pos) && !skipped.contains(pos)) {
				ripe.add(pos.immutable());
			}
		}
		return ripe;
	}

	private void harvest() {
		if (terrain.state(target).isAir()) {
			planting = false;
			if (bare.containsKey(target)) {
				harvested++;
				planting = hasSeed(bare.get(target));
				timer = 0;
			}
			if (!planting) {
				target = null;
			}
			return;
		}
		if (terrain.aimAt(target, null) == null) {
			if (!approach(target, PathSearch.see(terrain, target, null, false), false, null)) {
				skip();
			}
			return;
		}
		String seed = FarmTask.SEEDS.get(Terrain.id(terrain.state(target)));
		if (hands.dig(target) == Hands.Result.FAILED) {
			skip();
		} else if (seed != null) {
			bare.put(target, seed);
		}
	}

	private void plant() {
		String seed = bare.get(target);
		if (!terrain.state(target).isAir()) {
			bare.remove(target);
			target = null;
			return;
		}
		if (!hasSeed(seed)) {
			target = null;
			return;
		}
		if (++timer > PLANT_LIMIT) {
			skip();
			return;
		}
		if (hands.useOn(target.below(), Direction.UP, s -> Bag.id(s).equals(seed)) == Hands.Result.FAILED
				&& !approach(target, PathSearch.see(terrain, target.below(), Direction.UP, false), false, null)) {
			skip();
		}
	}
}
