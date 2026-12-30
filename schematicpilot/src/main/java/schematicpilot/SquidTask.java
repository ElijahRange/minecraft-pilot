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
	/** Deeper down than this there is not enough air for the way and the hunt. */
	private static final int DEEPEST = 24;
	/** Up it goes with this much air left, and more for every block of water over it. */
	private static final int AIR = 60;
	private static final int AIR_A_BLOCK = 5;
	private static final int FRESH_AIR = 280;
	private static final double AT_IT = 1.5;
	private static final double LOOT = 14;
	private static final int MAX_LOOTING = 200;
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
	/** On its way up for air, until it has enough of it again. */
	private boolean rising;
	private double nearest;
	private int vain;
	private net.minecraft.world.entity.item.ItemEntity loot;
	private int looting;

	SquidTask(Pilot pilot, int wanted) {
		super(pilot);
		this.wanted = wanted;
		this.before = gathered();
		this.start = terrain.feet();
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
		if (animal == null && !collecting() && loot()) {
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
			if (!wet() || swim(animal.getBoundingBox().getCenter())) {
				hit();
			}
			return;
		}
		if (wet() && clear(animal.getBoundingBox().getCenter())) {
			walker.cancel();
			goal = null;
			double gap = Math.sqrt(animal.distanceToSqr(terrain.player));
			if (gap < nearest - 0.5) {
				nearest = gap;
				vain = 0;
			}
			if (swim(animal.getBoundingBox().getCenter()) && ++vain > MAX_VAIN) {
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

	/** In the water or on top of it. */
	private boolean wet() {
		return terrain.player.isInWater() || Rules.water(terrain.state(terrain.feet().below()));
	}

	private boolean clear(net.minecraft.world.phys.Vec3 to) {
		// Seagrass and kelp are no obstacle.
		return terrain.level.clip(new net.minecraft.world.level.ClipContext(terrain.player.getEyePosition(), to, net.minecraft.world.level.ClipContext.Block.COLLIDER,
				net.minecraft.world.level.ClipContext.Fluid.NONE, terrain.player)).getType() == net.minecraft.world.phys.HitResult.Type.MISS;
	}

	/** Straight towards this, down there as well. Returns false while it goes up for air instead. */
	private boolean swim(net.minecraft.world.phys.Vec3 to) {
		var player = terrain.player;
		boolean under = player.isUnderWater();
		int air = player.getAirSupply();
		rising = rising ? air < FRESH_AIR : under && air < AIR + AIR_A_BLOCK * over();
		if (rising) {
			if (under) {
				Controls.turn(player, player.getYRot(), -90f);
				pilot.controls.dive = true;
				pilot.controls.forward = true;
				pilot.controls.sprint = true;
			}
			return false;
		}
		pilot.controls.dive = true;
		boolean aimed = Controls.lookAt(player, to);
		if (!under) {
			// Only with the head under water it can swim.
			pilot.controls.sneak = to.y < player.getY();
			pilot.controls.forward = aimed && Math.hypot(to.x - player.getX(), to.z - player.getZ()) > AT_IT;
		} else if (aimed && to.distanceTo(player.getEyePosition()) > AT_IT) {
			pilot.controls.forward = true;
			pilot.controls.sprint = true;
		}
		return true;
	}

	/** Blocks of water over its head. */
	private int over() {
		BlockPos up = BlockPos.containing(terrain.player.getEyePosition());
		int n = 0;
		while (n < DEEPEST * 2 && Rules.water(terrain.state(up.above(n)))) {
			n++;
		}
		return n;
	}

	/** Ink under water comes up very slowly, so it fetches that from down there. Returns true while it does. */
	private boolean loot() {
		if (loot != null && (!loot.isAlive() || ++looting > MAX_LOOTING || !sunk(loot))) {
			if (looting > MAX_LOOTING) {
				skipped.add(loot.getId());
			}
			loot = null;
		}
		if (loot == null && wet() && bag.room(what) > 0) {
			looting = 0;
			loot = terrain.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, terrain.player.getBoundingBox().inflate(LOOT),
					e -> e.isAlive() && e.getItem().is(what) && !skipped.contains(e.getId()) && sunk(e) && clear(e.position().add(0, 0.2, 0))).stream()
					.min(Comparator.comparingDouble(e -> e.distanceToSqr(terrain.player))).orElse(null);
		}
		if (loot == null) {
			return false;
		}
		swim(loot.position().add(0, 0.2, 0));
		if (!rising) {
			// Right into it, or it stays just out of reach.
			pilot.controls.forward = true;
		}
		return true;
	}

	private boolean sunk(Entity entity) {
		return Rules.water(terrain.state(entity.blockPosition().above())) && surface(entity.blockPosition());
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
				|| squid.hasCustomName() || squid.isLeashed() || squid.isVehicle() || !surface(squid.blockPosition())) {
			return false;
		}
		if (entity != this.animal && owned(squid.blockPosition())) {
			skipped.add(squid.getId());
			return false;
		}
		return true;
	}

	/** Open water with nothing over it, so that it gets straight up from there, and not too deep down in it. */
	private boolean surface(BlockPos at) {
		for (int up = 0; up <= DEEPEST; up++) {
			var state = terrain.state(at.above(up));
			if (state.isAir()) {
				return true;
			}
			if (!Rules.water(state)) {
				return false;
			}
		}
		return false;
	}

	/** Under water it is out of reach, but it comes up by itself. */
	@Override
	protected boolean fetches(BlockPos lies) {
		return !Rules.water(terrain.state(lies.above()));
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
