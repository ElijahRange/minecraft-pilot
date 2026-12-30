package schematicpilot;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.zombie.ZombieVillager;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;
import net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Which monsters may be gone after for their experience, and which belong to somebody. In doubt it is somebody's: a monster less is no
 * loss, and one out of a farm or with a name can't be brought back.
 */
final class Prey {
	/** Common, on foot, and not too strong. A creeper would tear up the land, and for zombie villagers see healable. */
	private static final Set<String> HUNTED = Set.of("zombie", "husk", "skeleton", "stray", "bogged", "parched", "spider", "cave_spider");
	/** These leave the player alone in daylight. */
	private static final Set<String> MOODY = Set.of("spider", "cave_spider");
	/** Room to walk about in that nobody would build a pen of. */
	private static final int SPACE = 400;
	private static final int FAR = 24;
	/** A shaft in a farm goes down further than any monster jumps by itself, and what matters is where it ends. */
	private static final int DEEP = 64;
	/** For so many ticks the last look at its surroundings counts. */
	private static final int FRESH = 40;
	/** This close to a spawner or a hopper it is part of a farm. */
	private static final double FARM = 12;
	/** The hoppers of one with a long drop are far below. */
	private static final int BELOW = 48;
	private static final double CROWD = 6;
	private static final int MANY = 5;
	private static final double BESIDE = 4;

	private record Look(int at, boolean penned, boolean farmed) { }

	private final Terrain terrain;
	/** The building site. Whatever is in there is no pen. */
	private final Predicate<BlockPos> site;
	private final Map<Integer, Look> looks = new HashMap<>();

	Prey(Terrain terrain, Predicate<BlockPos> site) {
		this.terrain = terrain;
		this.site = site;
	}

	/**
	 * A zombie villager can be healed, and may have been somebody's villager a moment ago. The player wants none of them hit, ever: not on
	 * a hunt, not in defence, not by a sweep, and whatever the setting for mending tools is.
	 */
	static boolean healable(Entity e) {
		return e instanceof ZombieVillager;
	}

	/** One of those is so close to this one that a sword would hit it too. With some to spare for lag. */
	static boolean healableBeside(Entity target) {
		return !target.level().getEntitiesOfClass(ZombieVillager.class, target.getBoundingBox().inflate(2, 1, 2), e -> e != target && e.isAlive()).isEmpty();
	}

	/** Has a name, or is on a lead, in a boat or a minecart, or behind a fence. Nobody lays a hand on these. */
	boolean kept(LivingEntity e) {
		return healable(e) || e.hasCustomName() || e instanceof Mob mob && mob.mayBeLeashed() || e.getRootVehicle() instanceof AbstractBoat || e.getRootVehicle() instanceof AbstractMinecart || penned(e);
	}

	/** Whether to go after this one. */
	boolean fair(LivingEntity e) {
		String kind = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
		if (!(e instanceof Enemy) || !(e instanceof Mob mob) || !HUNTED.contains(kind) || MOODY.contains(kind) && !mob.isAggressive()) {
			return false;
		}
		if (!e.isAlive() || e.isPassenger() || e.isVehicle() || e.isInWater() || !terrain.natural(ground(e))) {
			// On planks or cobblestone it may well be the floor of a farm.
			return false;
		}
		return !farmed(e) && !company(e) && !kept(e);
	}

	private BlockState ground(LivingEntity e) {
		return terrain.state(e.blockPosition().below());
	}

	private boolean farm(LivingEntity e) {
		BlockPos at = e.blockPosition();
		int far = (int) FARM;
		for (int x = at.getX() - far >> 4; x <= at.getX() + far >> 4; x++) {
			for (int z = at.getZ() - far >> 4; z <= at.getZ() + far >> 4; z++) {
				if (!terrain.level.hasChunk(x, z)) {
					continue;
				}
				for (BlockEntity block : terrain.level.getChunk(x, z).getBlockEntities().values()) {
					if ((block instanceof SpawnerBlockEntity || block instanceof TrialSpawnerBlockEntity || block instanceof HopperBlockEntity) && below(block.getBlockPos(), at)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static boolean below(BlockPos block, BlockPos at) {
		return Math.hypot(block.getX() - at.getX(), block.getZ() - at.getZ()) <= FARM && block.getY() <= at.getY() + FARM && block.getY() >= at.getY() - BELOW;
	}

	/** Too many of its kind for a chance meeting, or somebody right beside it who is no monster. */
	private boolean company(LivingEntity e) {
		int crowd = terrain.level.getEntitiesOfClass(LivingEntity.class, e.getBoundingBox().inflate(CROWD), o -> o instanceof Enemy && o.isAlive()).size();
		return crowd >= MANY || !terrain.level.getEntitiesOfClass(LivingEntity.class, e.getBoundingBox().inflate(BESIDE),
				o -> o != e && o != terrain.player && o.isAlive() && (!(o instanceof Enemy) || o.hasCustomName() || healable(o))).isEmpty();
	}

	/** Near a spawner or a hopper. */
	boolean farmed(LivingEntity e) {
		return look(e).farmed;
	}

	/** It can't get out of where it is, and the player is not in there with it. */
	boolean penned(LivingEntity e) {
		return look(e).penned;
	}

	private Look look(LivingEntity e) {
		int now = terrain.player.tickCount;
		if (looks.size() > 200) {
			looks.values().removeIf(l -> now - l.at > FRESH);
		}
		Look look = looks.get(e.getId());
		if (look == null || now - look.at > FRESH) {
			look = new Look(now, closed(e), farm(e));
			looks.put(e.getId(), look);
		}
		return look;
	}

	private boolean closed(Entity e) {
		BlockPos start = e.blockPosition();
		BlockPos me = terrain.feet();
		Set<BlockPos> seen = new HashSet<>(Set.of(start));
		Deque<BlockPos> next = new ArrayDeque<>(seen);
		while (!next.isEmpty()) {
			BlockPos pos = next.poll();
			if (seen.size() > SPACE || Math.abs(pos.getX() - start.getX()) > FAR || Math.abs(pos.getZ() - start.getZ()) > FAR || site.test(pos) || meets(pos, me)) {
				return false;
			}
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos to = pos.relative(side);
				if (!terrain.loaded(to)) {
					return false;
				}
				if (!room(to)) {
					// Up a step, unless that is a fence, and with room over the head.
					to = to.above();
					if (!room(to) || !open(pos.above(2)) || high(to.below())) {
						continue;
					}
				} else if (high(to.below())) {
					continue;
				}
				// On water it swims.
				for (int fall = 0; fall <= DEEP && open(to.below()) && !terrain.liquid(to); fall++) {
					to = to.below();
				}
				if (seen.add(to)) {
					next.add(to);
				}
			}
		}
		return true;
	}

	/** The player is right there, or stands higher up in the same shaft, on its own climbing blocks for example. */
	private boolean meets(BlockPos pos, BlockPos me) {
		if (pos.distSqr(me) <= 1) {
			return true;
		}
		if (pos.getX() != me.getX() || pos.getZ() != me.getZ() || pos.getY() > me.getY()) {
			return false;
		}
		for (BlockPos up = pos; up.getY() < me.getY(); up = up.above()) {
			if (!open(up) && !terrain.placed.contains(up)) {
				return false;
			}
		}
		return true;
	}

	private boolean room(BlockPos feet) {
		return open(feet) && open(feet.above());
	}

	private boolean open(BlockPos pos) {
		BlockState state = terrain.state(pos);
		return state.isAir() || state.getCollisionShape(terrain.level, pos).isEmpty() || state.is(Blocks.SNOW) && !terrain.deepSnow(pos);
	}

	/** Reaches up into the block above it, like a fence or a wall. */
	private boolean high(BlockPos pos) {
		VoxelShape shape = terrain.state(pos).getCollisionShape(terrain.level, pos);
		return !shape.isEmpty() && shape.max(Direction.Axis.Y) > 1;
	}
}
