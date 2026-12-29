package taskpilot;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.animal.Animal;

/**
 * Hunts for meat. Leaves named, leashed and young animals alone, and ones under a roof, always leaves two of each kind, and
 * can't get into fenced pens because it neither digs nor opens gates.
 */
final class HuntTask extends Task {
	private static final Set<String> PREY = Set.of("cow", "pig", "sheep", "rabbit");
	private static final double RADIUS = 40;
	private static final int LEAVE = 2;
	private static final int CHASE_LIMIT = 400;

	private final int wanted;
	private final Set<Integer> skipped = new HashSet<>();
	private Animal target;
	private BlockPos goingTo;
	private int ticks;
	private int settle;

	HuntTask(Pilot pilot, int wanted) {
		super(pilot);
		this.wanted = wanted;
	}

	@Override
	String status() {
		return "Hunting for food " + bag.count(Bag::food) + "/" + wanted;
	}

	@Override
	void tick() {
		if (settle > 0) {
			settle--;
			return;
		}
		if (target == null) {
			if (collect(Bag::food, 12)) {
				return;
			}
			if (bag.count(Bag::food) >= wanted || bag.full()) {
				finish("Done: got food.");
				return;
			}
			target = choose();
			ticks = 0;
			goingTo = null;
			if (target == null) {
				finish("No more animals to hunt nearby.");
			}
			return;
		}
		if (!target.isAlive()) {
			walker.cancel();
			target = null;
			settle = 25;
			return;
		}
		if (++ticks > CHASE_LIMIT) {
			skip();
			return;
		}
		if (pilot.guard.strike(target)) {
			walker.cancel();
			return;
		}
		if (!walker.active() || goingTo == null || goingTo.distSqr(target.blockPosition()) > 4) {
			goingTo = target.blockPosition();
			walker.start(PathSearch.near(goingTo), false, null);
		}
		if (walker.tick() == Hands.Result.FAILED) {
			skip();
		}
	}

	private void skip() {
		skipped.add(target.getId());
		walker.cancel();
		target = null;
	}

	private static String kind(Animal animal) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(animal.getType()).getPath();
	}

	private Animal choose() {
		List<Animal> animals = terrain.level.getEntitiesOfClass(Animal.class, terrain.player.getBoundingBox().inflate(RADIUS),
				a -> a.isAlive() && !a.isBaby() && PREY.contains(kind(a)));
		Animal best = null;
		for (Animal animal : animals) {
			if (skipped.contains(animal.getId()) || animal.hasCustomName() || animal.isLeashed() || animal.isPassenger() || animal.isVehicle()
					|| !terrain.level.canSeeSky(animal.blockPosition())) {
				continue;
			}
			long same = animals.stream().filter(a -> kind(a).equals(kind(animal))).count();
			if (same > LEAVE && (best == null || animal.distanceToSqr(terrain.player) < best.distanceToSqr(terrain.player))) {
				best = animal;
			}
		}
		return best;
	}
}
