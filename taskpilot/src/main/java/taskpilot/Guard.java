package taskpilot;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Fights off hostile mobs that come close, and goes after ones that are doing damage from further away. */
final class Guard {
	/** Peaceful unless provoked, or for piglins unless the player wears gold. Only fought when they are the ones attacking. */
	private static final Set<String> LEAVE_ALONE = Set.of("enderman", "zombified_piglin", "piglin");
	/** So long after the last hit from a piglin all angry ones count as attackers. */
	private static final int PROVOKED = 400;
	private static final double REACH = 2.9;
	/** Where to hit, from the feet up: the middle first, then whatever shows. */
	private static final double[] PARTS = {0.5, 0.85, 0.7, 0.3, 0.1};
	private static final double NOTICE = 3.5;
	private static final double CHASE = 16;
	private static final int ALERT_TICKS = 100;
	private static final int CHASE_LIMIT = 500;
	/** How far to follow something outside the area the task keeps to. */
	private static final double LEASH = 12;
	/** Too hurt to go after something that shoots. */
	private static final float HIDE_BELOW = 10;
	/** The same with several of them around, because then it goes fast. */
	private static final float HIDE_FROM_MANY = 14;
	private static final int MANY = 3;
	/** They walk that far in the time it takes to get two blocks up. */
	private static final double SWARM = 8;
	/** So many within reach at once, and a badly hurt player gets away instead of trading blows. */
	private static final int OUTNUMBERED = 2;
	private static final double BLAST = 7.5;
	private static final double[] BACK_OFF = {8, 5};
	/** How long to keep heading for the shore after coming up out of lava. */
	private static final int SHORE_LIMIT = 30;
	private static final int NO_ROOM = 20;
	private static final int LOW_AIR = 80;
	private static final int ENOUGH_AIR = 200;
	private final Minecraft mc;
	private final LocalPlayer player;
	private final Terrain terrain;
	private final Bag bag;
	private final Walker walker;
	private final Controls controls;
	private final Tricks tricks;
	final Aura aura;
	private static int provokedUntil;
	private int alert;
	private int chasing;
	private int rest;
	private BlockPos chasedTo;
	/** Where the player last was inside the task's area. */
	private BlockPos post;
	private boolean fleeing;
	private int cornered;
	private boolean hiding;
	private int noCover;
	/** It got out of sight and hasn't healed yet. */
	private boolean covered;
	private BlockPos ashore;
	private int shoreTicks;
	private boolean surfacing;
	private int seekAgain;
	/** With something overhead it takes longer, so it leaves earlier. */
	private static final int ROOFED_AIR = 230;
	private boolean steppingBack;
	private int noRoom;

	Guard(Minecraft mc, Terrain terrain, Bag bag, Walker walker, Controls controls, Tricks tricks) {
		this.mc = mc;
		this.player = terrain.player;
		this.terrain = terrain;
		this.bag = bag;
		this.walker = walker;
		this.controls = controls;
		this.tricks = tricks;
		this.aura = new Aura(mc, terrain, bag, tricks);
		walker.haste = true;
		provokedUntil = 0;
	}

	/** Returns true while it is dealing with something and the task should wait. digIn: leaves anything out of reach to the shelter. */
	boolean tick(boolean digIn) {
		if (escape()) {
			if (!surfacing) {
				endChase();
			}
			return true;
		}
		alert = player.hurtTime > 0 ? ALERT_TICKS : Math.max(0, alert - 1);
		if (player.hurtTime > 0 && player.getLastDamageSource() != null && player.getLastDamageSource().getEntity() instanceof Piglin) {
			provokedUntil = player.tickCount + PROVOKED;
		}
		rest = Math.max(0, rest - 1);
		noCover = Math.max(0, noCover - 1);
		BlockPos feet = terrain.feet();
		if (post == null || terrain.bounds.test(feet)) {
			post = feet;
		}
		if (backOff()) {
			// Also throws it back a little.
			aura.strike(true, true);
			return true;
		}
		// From too many it gets away and digs in. The aura then only hits with what is in hand, because digging needs that.
		boolean outnumbered = digIn && foes(NOTICE).size() >= OUTNUMBERED;
		if (outnumbered) {
			aura.strike(false, true);
		}
		boolean busy = !outnumbered && aura.tick(digIn || player.getHealth() <= HIDE_BELOW);
		if (busy && stepBack()) {
			return true;
		}
		steppingBack = false;
		// The aura takes care of the others on the way to whatever is shooting.
		LivingEntity foe = !busy ? nearestFoe(alert > 0 && rest == 0 ? CHASE : NOTICE) : foes(CHASE).stream().filter(Aura::shoots).min(Comparator.comparingDouble(e -> e.distanceToSqr(player))).orElse(null);
		if (foe == null) {
			endChase();
			return busy;
		}
		Vec3 eye = player.getEyePosition();
		Vec3 target = target(foe, eye);
		if (target != null && !tricks.on(Tricks.Kind.AURA) && !outnumbered) {
			endChase();
			fight(foe, target);
			return true;
		}
		if (digIn) {
			endChase();
			return busy;
		}
		if (alert == 0 || rest > 0) {
			return busy;
		}
		if (player.getHealth() <= HIDE_FROM_MANY && (player.getHealth() <= HIDE_BELOW || foes(CHASE).size() >= MANY) && hide()) {
			return true;
		}
		if (++chasing > CHASE_LIMIT || feet.distSqr(post) > LEASH * LEASH) {
			rest = ALERT_TICKS;
			endChase();
			return busy;
		}
		if (!walker.active() || chasedTo == null || chasedTo.distSqr(foe.blockPosition()) > 9) {
			chasedTo = foe.blockPosition();
			walker.start(PathSearch.near(chasedTo), false, null);
		}
		// A mob may be shooting from outside the area the task normally keeps to.
		// It only takes steps it can climb back up, or it could end up in a cave with no way out.
		Hands.Result result = walkAnywhere(1);
		if (result == Hands.Result.FAILED) {
			rest = ALERT_TICKS;
			endChase();
			return busy;
		}
		return true;
	}

	/** Something has hurt the player a moment ago, or is about to. */
	boolean threatened() {
		return alert > 0 || !foes(CHASE).isEmpty();
	}

	boolean many() {
		return foes(CHASE).size() >= MANY;
	}

	/** Several zombies close by. Trading blows with them on the ground goes badly. */
	boolean swarm() {
		return foes(SWARM).stream().filter(e -> e instanceof Zombie).count() >= MANY;
	}

	boolean shotAt() {
		return foes(CHASE).stream().anyMatch(e -> e instanceof RangedAttackMob && !(e instanceof Zombie));
	}

	boolean creeper(double range) {
		return foes(range).stream().anyMatch(e -> e instanceof Creeper);
	}

	boolean within(AABB space) {
		return !terrain.level.getEntitiesOfClass(LivingEntity.class, space, Guard::hostile).isEmpty();
	}

	/** Nobody is in the way of a block there. */
	boolean nobody(BlockPos pos) {
		return terrain.level.getEntitiesOfClass(LivingEntity.class, new AABB(pos)).isEmpty();
	}

	/** Where everything is that could be hitting the player in a moment. */
	List<BlockPos> close(double range) {
		return foes(range).stream().map(LivingEntity::blockPosition).toList();
	}

	/** The same for everything there is, in sight or not. */
	List<BlockPos> around(double range) {
		return terrain.level.getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(range), Guard::hostile).stream().map(LivingEntity::blockPosition).toList();
	}

	/** Hits whatever has got into this space. Returns false when nothing has, or it can't be hit. */
	boolean clear(AABB space) {
		List<LivingEntity> in = terrain.level.getEntitiesOfClass(LivingEntity.class, space, Guard::hostile);
		// Several in one place all look the same to the crosshair, and then every one gets a hit and none of them dies.
		return in.size() >= OUTNUMBERED ? weakest(in, REACH) : in.stream().anyMatch(this::strike);
	}

	/** One after the other instead of all a little. By its own message, so it doesn't matter where the player looks. */
	private boolean weakest(List<LivingEntity> foes, double reach) {
		LivingEntity foe = foes.stream().filter(e -> e.getBoundingBox().distanceToSqr(player.getEyePosition()) <= reach * reach)
				.min(Comparator.comparingDouble(LivingEntity::getHealth)).orElse(null);
		if (foe == null) {
			return false;
		}
		if (armed(foe) && player.getAttackStrengthScale(0.5f) >= 0.95f) {
			mc.gameMode.attack(player, foe);
		}
		return true;
	}

	/** Nothing hostile this close, in sight or not. */
	boolean quiet(double range) {
		return terrain.level.getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(range), Guard::hostile).isEmpty();
	}

	static boolean hostile(LivingEntity e) {
		return e instanceof Enemy && e.isAlive() && (!LEAVE_ALONE.contains(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath())
				|| e instanceof Mob mob && mob.isAggressive() && (!(e instanceof Piglin) || provoked()) || e instanceof Enderman man && man.isCreepy());
	}

	/** Piglins look just as angry while they hunt hoglins. Hitting one of those turns all of them against the player, gold or not. */
	private static boolean provoked() {
		LocalPlayer player = Minecraft.getInstance().player;
		return player == null || player.tickCount < provokedUntil || !wearsGold(player);
	}

	/** One piece of it, and piglins don't attack by themselves. */
	static boolean wearsGold(LivingEntity who) {
		return Stream.of(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET).anyMatch(slot -> who.getItemBySlot(slot).is(ItemTags.PIGLIN_SAFE_ARMOR));
	}

	/** Out of lava, and up for air. */
	private boolean escape() {
		if (player.isInLava()) {
			BlockPos at = player.blockPosition();
			BlockPos shore = null;
			for (BlockPos p : BlockPos.betweenClosed(at.offset(-5, -1, -5), at.offset(5, 3, 5))) {
				if (terrain.passable(p) && terrain.passable(p.above()) && terrain.floor(p.below()) && (shore == null || p.distSqr(at) < shore.distSqr(at))) {
					shore = p.immutable();
				}
			}
			controls.jump = true;
			if (shore != null) {
				Vec3 way = Vec3.atBottomCenterOf(shore).subtract(player.position());
				controls.forward = Controls.turn(player, (float) Math.toDegrees(Math.atan2(way.z, way.x)) - 90f, 0);
			}
			ashore = shore;
			shoreTicks = 0;
			tricks.shootUp(shore);
			return true;
		}
		if (ashore != null && !player.onGround() && ++shoreTicks < SHORE_LIMIT) {
			// Above the lava now. Without this it would come down in the same place.
			tricks.drift(ashore);
			return true;
		}
		ashore = null;
		return breathe();
	}

	/** Up for air, and round whatever is in the way up. */
	private boolean breathe() {
		boolean under = player.isUnderWater();
		boolean roofed = under && roofed();
		int air = player.getAirSupply();
		if (!(surfacing ? player.isInWater() && air < ENOUGH_AIR : under && air < (roofed ? ROOFED_AIR : LOW_AIR))) {
			if (surfacing) {
				walker.cancel();
			}
			surfacing = false;
			return false;
		}
		if (!surfacing) {
			walker.cancel();
		}
		surfacing = true;
		tricks.up();
		if (roofed && player.tickCount >= seekAgain) {
			if (!walker.active()) {
				walker.start(PathSearch.air(terrain), true, null);
			}
			if (walkAnywhere(Terrain.SAFE_DROP) == Hands.Result.BUSY) {
				return true;
			}
			walker.cancel();
			seekAgain = player.tickCount + 40;
		}
		controls.jump = true;
		if (under) {
			tricks.shootUp(null);
		}
		return true;
	}

	private boolean roofed() {
		BlockPos up = BlockPos.containing(player.getEyePosition());
		while (terrain.water(up)) {
			up = up.above();
		}
		return !terrain.passable(up);
	}

	/** Hits one particular animal once it is within reach. Returns false while it is too far away. */
	boolean strike(LivingEntity target) {
		if (tricks.on(Tricks.Kind.REACH)) {
			return aura.hunt(target);
		}
		Vec3 part = target(target, player.getEyePosition());
		if (part == null) {
			return false;
		}
		fight(target, part);
		return true;
	}

	/** Which part of it can be hit from here, or null. It may stand behind a block with only its head showing. */
	private Vec3 target(LivingEntity foe, Vec3 eye) {
		if (foe.getBoundingBox().distanceToSqr(eye) > REACH * REACH) {
			return null;
		}
		Vec3 feet = foe.position();
		for (double part : PARTS) {
			Vec3 point = feet.add(0, foe.getBbHeight() * part, 0);
			// The game's own check is on the crosshair: 3 blocks to where it enters the body.
			if (terrain.clip(eye, point) == null && foe.getBoundingBox().clip(eye, point).map(at -> at.distanceToSqr(eye) <= 9).orElse(true)) {
				return point;
			}
		}
		return null;
	}

	/** Gets away from a creeper about to go off. From this far it calms down again, or goes off without doing harm. */
	private boolean backOff() {
		Creeper creeper = terrain.level.getEntitiesOfClass(Creeper.class, player.getBoundingBox().inflate(BLAST),
						e -> e.isAlive() && (e.getSwellDir() > 0 || e.isIgnited()))
				.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(player))).orElse(null);
		if (creeper == null) {
			if (fleeing) {
				walker.cancel();
			}
			fleeing = false;
			cornered = 0;
			return false;
		}
		if (cornered >= BACK_OFF.length || (!fleeing && (creeper.getSwelling(1f) < 0.15f || aura.finishes(creeper)))) {
			return false;
		}
		if (!fleeing || !walker.active()) {
			fleeing = true;
			chasedTo = null;
			walker.start(PathSearch.away(creeper.blockPosition(), BACK_OFF[cornered]), false, null);
		}
		if (walkAnywhere(Terrain.SAFE_DROP) == Hands.Result.FAILED && ++cornered >= BACK_OFF.length) {
			// Nowhere to go, so fighting is the better chance.
			fleeing = false;
			return false;
		}
		return true;
	}

	/**
	 * Gets out of the shooters' sight, so there is time to eat and heal. On open ground that is being dug out anyway, a hole
	 * two blocks deep does it. Returns false when there is no cover.
	 */
	private boolean hide() {
		if (noCover > 0) {
			return false;
		}
		if (!hiding || !walker.active()) {
			Pilot.debug("taking cover at " + player.getHealth() + " health");
			hiding = true;
			chasedTo = null;
			List<LivingEntity> foes = foes(CHASE);
			boolean dig = terrain.extraBreakable.test(terrain.feet().below());
			walker.start(PathSearch.within(pos -> foes.stream().allMatch(foe -> outOfSight(foe, pos)), terrain.feet()), dig, null);
		}
		Hands.Result result = walkAnywhere(Terrain.SAFE_DROP);
		if (result == Hands.Result.FAILED) {
			noCover = ALERT_TICKS;
			hiding = false;
			return false;
		}
		covered |= result == Hands.Result.DONE;
		return true;
	}

	/** Whether it has just taken cover, where the player should heal before going on. Only says so once. */
	boolean tookCover() {
		boolean took = covered;
		covered = false;
		return took;
	}

	private boolean outOfSight(LivingEntity foe, BlockPos pos) {
		Vec3 from = foe.getEyePosition();
		return terrain.clip(from, Vec3.atBottomCenterOf(pos).add(0, 1.62, 0)) != null && terrain.clip(from, Vec3.atCenterOf(pos)) != null;
	}

	private Hands.Result walkAnywhere(int maxDrop) {
		Predicate<BlockPos> bounds = terrain.bounds;
		int drop = terrain.maxDrop;
		terrain.bounds = p -> true;
		terrain.maxDrop = maxDrop;
		Hands.Result result = walker.tick();
		terrain.bounds = bounds;
		terrain.maxDrop = drop;
		return result;
	}

	/** Out of reach of what bites, while the aura goes on hitting it from there. */
	private boolean stepBack() {
		if (noRoom > player.tickCount || !steppingBack && !aura.crowded()) {
			return false;
		}
		if (!steppingBack) {
			endChase();
			walker.start(aura.room(), false, null);
			steppingBack = true;
		}
		Hands.Result result = walkAnywhere(1);
		if (result == Hands.Result.FAILED) {
			noRoom = player.tickCount + NO_ROOM;
		}
		steppingBack = result == Hands.Result.BUSY;
		return steppingBack;
	}

	private void endChase() {
		steppingBack = false;
		walker.cancel();
		hiding = false;
		chasing = 0;
		chasedTo = null;
	}

	private LivingEntity nearestFoe(double range) {
		// Nobody gets at a ghast on foot. Going on with the work leads out of its sight.
		return foes(range).stream().filter(e -> !(e instanceof Ghast)).min(Comparator.comparingDouble(e -> e.distanceToSqr(player))).orElse(null);
	}

	private List<LivingEntity> foes(double range) {
		return terrain.level.getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(range), e -> hostile(e)
						&& e.distanceToSqr(player) <= (range + 1) * (range + 1) && player.hasLineOfSight(e));
	}

	/** A sword is quicker than an axe and hits several at once. Not with a villager, a friend or a pet beside the monster. */
	private boolean armed(LivingEntity foe) {
		return hostile(foe) && aura.careful(foe) ? aura.arm(true) : bag.hasWeapon() ? bag.equip(bag.count(Bag::sword) > 0 ? Bag::sword : Bag::weapon) : bag.putAwayWorn();
	}

	private void fight(LivingEntity foe, Vec3 point) {
		boolean ready = armed(foe);
		boolean aimed = Controls.lookAt(player, point);
		if (ready && aimed && player.getAttackStrengthScale(0.5f) >= 0.95f && !inBetween(foe, point)) {
			KeyMapping.click(KeyMappingHelper.getBoundKeyOf(mc.options.keyAttack));
		}
	}

	/** The click hits whoever comes first, and that must not be a friend or a pet. */
	private boolean inBetween(LivingEntity foe, Vec3 point) {
		Vec3 eye = player.getEyePosition();
		return !terrain.level.getEntitiesOfClass(LivingEntity.class, new AABB(eye, point).inflate(1),
				e -> e != player && e != foe && e.isAlive() && !hostile(e) && e.getBoundingBox().inflate(0.3).clip(eye, point).isPresent()).isEmpty();
	}
}
