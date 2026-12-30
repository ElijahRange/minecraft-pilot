package schematicpilot;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** Swims under water: to a place down there and to what lies there, and up again before the air runs out. */
final class Dive {
	/** Deeper down than this there is not enough air for the way and the work. */
	private static final int DEEPEST = 24;
	/** Up it goes with this much air left, and more for every block of water over it. */
	private static final int AIR = 60;
	private static final int AIR_A_BLOCK = 5;
	private static final int FRESH_AIR = 280;
	private static final double AT_IT = 1.5;
	private static final double LOOT = 14;
	private static final int MAX_LOOTING = 200;

	private final Pilot pilot;
	private final Terrain terrain;
	/** On its way up for air, until it has enough of it again. */
	private boolean rising;
	private final Set<Integer> skipped = new HashSet<>();
	private ItemEntity loot;
	private int looting;

	Dive(Pilot pilot) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
	}

	/** In the water or on top of it. */
	boolean wet() {
		return terrain.player.isInWater() || Rules.water(terrain.state(terrain.feet().below()));
	}

	boolean clear(Vec3 to) {
		// Seagrass and kelp are no obstacle.
		return terrain.level.clip(new ClipContext(terrain.player.getEyePosition(), to, ClipContext.Block.COLLIDER,
				ClipContext.Fluid.NONE, terrain.player)).getType() == HitResult.Type.MISS;
	}

	/** Straight towards this, down there as well. Returns false while it goes up for air instead. */
	boolean swim(Vec3 to) {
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
			// Sneaking on the bank, it would never get over the edge.
			pilot.controls.sneak = to.y < player.getY() && wet();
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

	/** What lies under water comes up very slowly, so it fetches that from down there. Returns true while it does. */
	/** What it could not get at a while ago may have drifted to a better place. */
	void forget() {
		skipped.clear();
	}

	boolean loot(Item what) {
		return loot(what, false);
	}

	/** bank: also from dry land right beside the water. */
	boolean loot(Item what, boolean bank) {
		if (loot != null && (!loot.isAlive() || ++looting > MAX_LOOTING || !sunk(loot))) {
			if (looting > MAX_LOOTING) {
				skipped.add(loot.getId());
			}
			loot = null;
		}
		if (loot == null && (wet() || bank) && pilot.bag.room(what) > 0) {
			looting = 0;
			loot = terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(LOOT),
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

	/** In the water, also right at the top of it. Walking on the water it gets over that, but never at it. */
	private boolean sunk(Entity entity) {
		return Rules.water(terrain.state(entity.blockPosition())) && surface(entity.blockPosition());
	}

	/** Open water with nothing over it, so that it gets straight up from there, and not too deep down in it. */
	boolean surface(BlockPos at) {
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
}
