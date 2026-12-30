package schematicpilot;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/** Hunts squid in rivers and seas for their ink, and dives after them. No other animal, and none that belongs to somebody. */
final class SquidTask extends Task {
	private static final int WAIT = 40;
	private static final int MAX_CHASE = 400;
	/** From the surface down to one that swims below it. The server allows this much. */
	private static final double DOWN = 4.8;
	/** New ones come into the water all the time, so it stays by the same river and goes up and down there. */
	private static final int ALONG = 48;
	private static final int COME = 160;
	/** There are never more than about five within 128 blocks, so it goes for those further off as well. */
	private static final int SIGHT = 100;
	private static final int NEAR = 24;
	private static final int MAX_ROUNDS = 40;
	private static final int ANSWER = 12;
	private static final int BUILT_NEAR = 6;
	/** Without getting any nearer for so long, there is something in the way. */
	private static final int MAX_VAIN = 60;
	private static final int[][] ROUND = {{1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}, {0, -1}, {1, -1}};

	private final Item what = Items.INK_SAC;
	private final int wanted;
	private final int before;
	private final Set<Integer> skipped = new HashSet<>();
	private final BlockPos start;
	private Entity animal;
	/** One it can see, but is still on its way to. */
	private Entity far;
	private BlockPos goal;
	private int chased;
	private int asked;
	private int waited;
	private int round;
	private Task way;
	private final Dive dive;
	private double nearest;
	private int vain;

	SquidTask(Pilot pilot, int wanted) {
		super(pilot);
		this.wanted = wanted;
		this.before = gathered();
		this.start = terrain.feet();
		this.dive = new Dive(pilot);
	}

	private int gathered() {
		return bag.count(s -> s.is(what));
	}

	private int gained() {
		return gathered() - before;
	}

	@Override
	String status() {
		return "Hunting squid for ink_sac " + Math.max(0, gained()) + "/" + wanted + (way == null ? "" : ", looking for more");
	}

	@Override
	void tick() {
		if (way != null) {
			way.tick();
			if (way.result() != null || near(find()) && !pilot.wings.busy()) {
				if (way.result() != null && far != null && !near(far)) {
					skipped.add(far.getId());
				}
				far = null;
				way = null;
				walker.cancel();
				waited = 0;
			}
			return;
		}
		if (animal == null && !collecting() && dive.loot(what)) {
			return;
		}
		if ((animal == null || collecting()) && collect(s -> s.is(what), 10)) {
			return;
		}
		if (gained() >= wanted) {
			finish("Done: gathered " + gained() + " ink_sac.");
			return;
		}
		if (bag.room(what) <= 0 && !bag.tossJunk(terrain.player.getYRot(), s -> !s.is(what)) && !bag.tossPlenty(terrain.player.getYRot(), s -> !s.is(what))) {
			finish("Inventory is full. Gathered " + gained() + " ink_sac.");
			return;
		}
		if (animal == null || !animal.isAlive() || !fits(animal) || ++chased > MAX_CHASE) {
			if (animal != null && chased > MAX_CHASE) {
				skipped.add(animal.getId());
			}
			boolean had = animal != null;
			animal = null;
			walker.cancel();
			if (had) {
				// What it gave falls to the ground first.
				waited = WAIT - ANSWER;
				return;
			}
			if (waited > 0 && waited++ < WAIT) {
				return;
			}
			animal = find();
			chased = 0;
			nearest = Double.MAX_VALUE;
			vain = 0;
			goal = null;
			if (animal == null) {
				if (waited == 0) {
					// It may only have come here just now, and the server tells about them bit by bit.
					waited = 1;
				} else {
					further();
				}
				return;
			}
			waited = 0;
			if (!near(animal)) {
				far = animal;
				animal = null;
				way = WalkTask.over(pilot, top(far), 16);
				return;
			}
		}
		if (animal.getBoundingBox().distanceToSqr(terrain.player.getEyePosition()) < DOWN * DOWN) {
			walker.cancel();
			if (!dive.wet() || dive.swim(animal.getBoundingBox().getCenter())) {
				hit();
			}
			return;
		}
		if (dive.wet() && dive.clear(animal.getBoundingBox().getCenter())) {
			walker.cancel();
			goal = null;
			double gap = Math.sqrt(animal.distanceToSqr(terrain.player));
			if (gap < nearest - 0.5) {
				nearest = gap;
				vain = 0;
			}
			if (dive.swim(animal.getBoundingBox().getCenter()) && ++vain > MAX_VAIN) {
				skipped.add(animal.getId());
				animal = null;
			}
			return;
		}
		if (!walker.active() || goal.distSqr(animal.blockPosition()) > 9) {
			if (goal != null && walker.active() && chased % 10 != 0) {
				walker.tick();
				return;
			}
			goal = top(animal);
			walker.start(PathSearch.closer(goal, 1.5), true, Bag::scaffold);
			return;
		}
		if (walker.tick() == Hands.Result.FAILED) {
			skipped.add(animal.getId());
			animal = null;
		}
	}

	private boolean near(Entity entity) {
		return entity != null && Math.hypot(entity.getX() - terrain.player.getX(), entity.getZ() - terrain.player.getZ()) <= NEAR;
	}

	/** On the water over it. */
	private BlockPos top(Entity entity) {
		BlockPos up = entity.blockPosition();
		while (Rules.water(terrain.state(up))) {
			up = up.above();
		}
		return up;
	}

	private void hit() {
		boolean beside = Prey.healableBeside(animal);
		bag.wield(beside, beside || Mending.on());
		if (beside && terrain.player.getMainHandItem().is(net.minecraft.tags.ItemTags.SWORDS)) {
			return;
		}
		if (!Controls.lookAt(terrain.player, animal.getBoundingBox().getCenter()) || terrain.player.tickCount - asked < 1) {
			return;
		}
		if (terrain.player.getAttackStrengthScale(0.5f) >= 1) {
			asked = terrain.player.tickCount;
			pilot.mc.gameMode.attack(terrain.player, animal);
		}
	}

	private void further() {
		if (round >= MAX_ROUNDS) {
			finish("No more squid around here. Gathered " + gained() + " ink_sac.");
			return;
		}
		if (waited++ < COME) {
			return;
		}
		// New ones come where there is water around, not on land.
		BlockPos next;
		do {
			int[] to = ROUND[round % ROUND.length];
			int away = ALONG * (1 + round++ / ROUND.length);
			next = new BlockPos(start.getX() + to[0] * away, terrain.level.getSeaLevel() - 1, start.getZ() + to[1] * away);
		} while (round < MAX_ROUNDS && terrain.loaded(next) && !Rules.water(terrain.state(next)));
		way = WalkTask.over(pilot, next, 12);
	}

	private Entity find() {
		return terrain.level.getEntitiesOfClass(AgeableMob.class, terrain.player.getBoundingBox().inflate(SIGHT), this::fits).stream()
				.min(Comparator.comparingDouble(a -> a.distanceToSqr(terrain.player))).orElse(null);
	}

	private boolean fits(Entity entity) {
		if (!(entity instanceof AgeableMob squid) || !squid.isAlive() || squid.isBaby() || skipped.contains(squid.getId())
				|| !BuiltInRegistries.ENTITY_TYPE.getKey(squid.getType()).getPath().equals("squid")
				|| squid.hasCustomName() || squid.isLeashed() || squid.isVehicle() || !dive.surface(squid.blockPosition())) {
			return false;
		}
		if (entity != this.animal && owned(squid.blockPosition())) {
			skipped.add(squid.getId());
			return false;
		}
		return true;
	}

	/** In the water it dives for it. */
	@Override
	protected boolean fetches(BlockPos lies) {
		return !Rules.water(terrain.state(lies));
	}

	/** Fences and the like close by mean that it is somebody's. */
	private boolean owned(BlockPos at) {
		if (pilot.site.test(at)) {
			return true;
		}
		for (BlockPos pos : BlockPos.betweenClosed(at.offset(-BUILT_NEAR, -2, -BUILT_NEAR), at.offset(BUILT_NEAR, 2, BUILT_NEAR))) {
			if (DigTask.built(terrain, pos)) {
				return true;
			}
		}
		return false;
	}
}
