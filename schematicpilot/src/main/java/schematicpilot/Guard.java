package schematicpilot;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.Difficulty;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.RangedAttackMob;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

/** Keeps the player alive from tick to tick: out of lava and blasts, away from what is too strong, and fighting the rest. */
final class Guard {
	/** Only fought when they are after the player already. */
	private static final Set<String> NEUTRAL = Set.of("enderman", "zombified_piglin", "piglin", "spider", "cave_spider");
	private static final Set<String> STEP_AWAY = Set.of("inFire", "campfire", "hotFloor", "cactus", "sweetBerryBush", "freeze", "stalagmite");
	private static final double NOTICE = 5;
	/** Far enough to walk away from the build before it arrives. */
	private static final double CREEPER_NOTICE = 10;
	private static final double CHASE = 16;
	/** A creeper lights its fuse at 3 blocks and a sword reaches just as far, so between two hits the player steps back to here. */
	private static final double KEEP = 3.5;
	/** The server allows 3 blocks more than usual. A good part of it is left for lag. */
	private static final double LONG_REACH = 4.9;
	private static final double SHOOT_UP = 0.4;
	private static final int SHORE_LIMIT = 30;
	private static final int ALERT_TICKS = 100;
	private static final int CAREFUL = 40;
	private static final int CHASE_LIMIT = 500;
	private static final int PATIENCE = 160;
	private static final int FORGET = 400;
	/** One that is only in view at the top of a jump stops every climb there, and is never in view for long enough to be hit. */
	private static final int MAX_GLIMPSES = 6;
	private static final int GLIMPSE_GAP = 200;
	private static final double BLAST = 7.5;
	private static final double[] BACK_OFF = {8, 5};
	private static final int CLEAR_OF_BUILD = 4;
	private static final float WEAK = 6;
	/** The same against a crowd. */
	private static final float TIRED = 10;
	private static final double FLEE_FROM = 9;
	private static final double FLEE_TO = 18;
	private static final int MANY = 4;
	private static final int LOW_AIR = 120;
	private static final int ENOUGH_AIR = 250;
	/** With something overhead it takes longer, so it leaves earlier. */
	private static final int ROOFED_AIR = 230;
	private static final int WATER_NEAR = 8;

	private final Minecraft mc;
	private final LocalPlayer player;
	private final Terrain terrain;
	private final Bag bag;
	private final Walker walker;
	private final Hands hands;
	private final Controls controls;
	private final Predicate<BlockPos> site;
	private final Tricks tricks;
	/** It goes looking for monsters by itself right now, see Mender. */
	boolean hunting;
	/** Blows from somebody it does not hit back. */
	int pestered;
	/** Who that was, for the player to read. */
	String pest = "";
	private int hurtBefore;
	/** Who belongs to somebody. */
	final Prey prey;
	/** Monsters that turned out to be out of reach, and until when to leave them. */
	private final Map<Integer, Integer> ignored = new HashMap<>();
	private final Set<Integer> glimpsed = new java.util.HashSet<>();
	/** How often it has gone out of the way of one that it does not hit, and whom it has complained about. */
	private static final int MAX_FLIGHTS = 2;
	private final Map<Integer, Integer> flights = new HashMap<>();
	private final Set<Integer> told = new java.util.HashSet<>();
	private boolean engaged;
	private int glimpses;
	private int glimpseAt;
	private BlockPos glimpseFrom;
	private int clock;
	private int alert;
	private int careful;
	private int strict;
	private int chasing;
	private int waiting;
	private int rest;
	private int tired;
	private BlockPos chasedTo;
	private boolean fleeing;
	private boolean running;
	private boolean meeting;
	private boolean surfacing;
	private int seekAgain;
	private BlockPos ashore;
	private int shoreTicks;
	private int cornered;
	private int hitId = -1;
	private float hitHealth;
	private int stepping;
	private boolean dousing;
	private int douseAt;

	Guard(Pilot pilot) {
		this.mc = pilot.mc;
		this.tricks = pilot.tricks;
		this.prey = new Prey(pilot.terrain, p -> pilot.site.test(p));
		this.terrain = pilot.terrain;
		this.player = terrain.player;
		this.bag = pilot.bag;
		this.controls = pilot.controls;
		this.hands = new Hands(terrain, bag, controls);
		this.walker = new Walker(terrain, bag, controls, hands);
		walker.strides = tricks.on(Tricks.Kind.PACE);
		this.site = p -> pilot.site.test(p);
	}

	/** Returns true while it is dealing with something and the task should wait. */
	boolean tick() {
		clock++;
		if (clock % 200 == 0) {
			ignored.values().removeIf(until -> until < clock);
		}
		alert = player.hurtTime > 0 && attacker() != null ? ALERT_TICKS : Math.max(0, alert - 1);
		boolean fresh = player.hurtTime > hurtBefore;
		hurtBefore = player.hurtTime;
		if (fresh && attacker() instanceof LivingEntity e && spared(e)) {
			pestered++;
			pest = pest(e);
		}
		rest = Math.max(0, rest - 1);
		tired = Math.max(0, tired - 1);
		if (escape()) {
			return true;
		}
		if (terrain.level.getDifficulty() == Difficulty.PEACEFUL) {
			return false;
		}
		if (backOff()) {
			return true;
		}
		if (player.hurtTime > 0 && attacker() != null && glimpsed.remove(attacker().getId())) {
			ignored.remove(attacker().getId());
		}
		List<LivingEntity> seen = foes();
		LivingEntity foe = pick(seen);
		if (foe == null && leave()) {
			return true;
		}
		if (foe == null) {
			endChase();
			running = false;
			engaged = false;
			return false;
		}
		if (glimpse(seen)) {
			return false;
		}
		double gap = gap(foe);
		if (outmatched(foe, seen)) {
			if (flee(seen)) {
				return true;
			}
			if (!bag.armed() && foe instanceof RangedAttackMob && gap > reach()) {
				// It keeps up and goes on shooting, and going after it with bare hands would be worse.
				endChase();
				return false;
			}
		}
		if (foe instanceof Creeper && gap > NOTICE) {
			return meet(foe);
		}
		if (gap <= NOTICE && !(foe instanceof RangedAttackMob && gap > reach())) {
			if (++waiting > PATIENCE) {
				Pilot.debug("leaving a " + name(foe) + " alone that does not come closer");
				ignored.put(foe.getId(), clock + FORGET);
				waiting = 0;
				return false;
			}
			walker.cancel();
			fight(foe, gap);
			return true;
		}
		return chase(foe);
	}

	/** In and out of view, again and again at the same place and without doing any harm: such a one is left alone, and the work goes on. */
	private boolean glimpse(List<LivingEntity> seen) {
		if (player.hurtTime > 0) {
			glimpses = 0;
		}
		if (engaged) {
			return false;
		}
		engaged = true;
		BlockPos at = player.blockPosition();
		boolean again = glimpseFrom != null && glimpseFrom.distManhattan(at) <= 2 && clock - glimpseAt < GLIMPSE_GAP;
		glimpses = again ? glimpses + 1 : 1;
		glimpseFrom = again ? glimpseFrom : at;
		glimpseAt = clock;
		if (glimpses < MAX_GLIMPSES) {
			return false;
		}
		glimpses = 0;
		engaged = false;
		seen.stream().filter(e -> gap(e) <= CREEPER_NOTICE).forEach(e -> {
			Pilot.debug("leaving a " + name(e) + " alone that keeps coming in and out of view, " + (int) gap(e) + " blocks from " + at.toShortString());
			ignored.put(e.getId(), clock + FORGET);
			glimpsed.add(e.getId());
		});
		endChase();
		return true;
	}

	/** None of those around is worth breaking off the work for, until one of them does harm. */
	void leaveAll() {
		near(CHASE).stream().filter(this::hostile).forEach(e -> {
			ignored.put(e.getId(), clock + FORGET);
			glimpsed.add(e.getId());
		});
		endChase();
	}

	/** For the log. */
	String nearest() {
		return near(CHASE).stream().filter(this::hostile).min(Comparator.comparingDouble(this::gap)).map(e -> "a " + name(e) + " " + (int) gap(e) + " blocks away"
				+ (player.hasLineOfSight(e) ? "" : ", out of view")).orElse("nothing in sight");
	}

	/** Something is close enough that an open window has to be closed. */
	boolean threatened() {
		return player.hurtTime > 0 || terrain.level.getDifficulty() != Difficulty.PEACEFUL && pick(foes()) != null;
	}

	/** How many monsters are this close, whether it sees them or not. A creeper counts for three. */
	int around(double range) {
		return near(range).stream().filter(this::hostile).mapToInt(e -> e instanceof Creeper ? 3 : 1).sum();
	}

	/** Somebody has done harm within the last few seconds. */
	boolean alarmed() {
		return alert > 0;
	}

	// ---- Who

	private static String name(Entity entity) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getPath();
	}

	private List<LivingEntity> near(double range) {
		return terrain.level.getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(range),
				e -> e instanceof Enemy && e.isAlive() && e.distanceToSqr(player) <= range * range);
	}

	/** Who did the last damage, or null when it was not somebody. */
	private Entity attacker() {
		DamageSource source = player.getLastDamageSource();
		return source == null ? null : source.getEntity();
	}

	/** Never hit, not even when it hits first. The player goes out of its way instead. */
	private boolean spared(LivingEntity e) {
		return Prey.healable(e) || Mending.on() && e instanceof Enemy && prey.kept(e);
	}

	private static String pest(LivingEntity e) {
		return Prey.healable(e) ? "A zombie villager" : "A " + name(e).replace('_', ' ') + " with a name, or out of a pen,";
	}

	private boolean hostile(LivingEntity e) {
		if (Prey.healable(e)) {
			return false;
		}
		if (hunting && !(e instanceof Creeper) && prey.farmed(e) && !(alert > 0 && attacker() == e)) {
			// The hunt goes past somebody's farm. Those in there are not touched, unless one of them begins.
			return false;
		}
		if (Mending.on() && prey.kept(e)) {
			// Not even when it hits first. The player goes out of its way instead.
			return false;
		}
		if (e.hasCustomName()) {
			// Somebody keeps this one.
			return alert > 0 && attacker() == e;
		}
		return !NEUTRAL.contains(name(e)) || e instanceof Mob mob && mob.isAggressive() || e instanceof Enderman man && man.isCreepy() || alert > 0 && attacker() == e;
	}

	/** Everything in view that is after the player, nearest first. */
	private List<LivingEntity> foes() {
		return near(CHASE).stream().filter(e -> hostile(e) && ignored.getOrDefault(e.getId(), 0) < clock && player.hasLineOfSight(e))
				.sorted(Comparator.comparingDouble(e -> e.distanceToSqr(player))).toList();
	}

	private double gap(LivingEntity e) {
		return Math.sqrt(e.getBoundingBox().distanceToSqr(player.getEyePosition()));
	}

	private double reach() {
		return tricks.on(Tricks.Kind.AURA) ? LONG_REACH : player.entityInteractionRange() - 0.05;
	}

	private LivingEntity pick(List<LivingEntity> seen) {
		for (LivingEntity e : seen) {
			// A creeper far below does nothing as long as the player stays up.
			double notice = e instanceof Creeper && Math.abs(e.getY() - player.getY()) < 2.5 ? CREEPER_NOTICE : NOTICE;
			if (gap(e) <= notice) {
				return e;
			}
		}
		if (alert == 0 || rest > 0) {
			return null;
		}
		return seen.stream().filter(e -> e == attacker()).findFirst().orElse(seen.isEmpty() ? null : seen.getFirst());
	}

	/** The first thing the crosshair would hit that is not a block. */
	static Entity inFront(LocalPlayer player, double range) {
		Vec3 eye = player.getEyePosition();
		Vec3 look = player.getViewVector(1f).scale(range);
		EntityHitResult hit = ProjectileUtil.getEntityHitResult(player, eye, eye.add(look), player.getBoundingBox().expandTowards(look).inflate(1),
				e -> !e.isSpectator() && e.isPickable(), range * range);
		return hit == null ? null : hit.getEntity();
	}

	// ---- Fighting

	private void fight(LivingEntity foe, double gap) {
		if (foes().stream().anyMatch(e -> gap(e) <= LONG_REACH && beside(e))) {
			// For a while, or somebody walking about would have it change weapons all the time.
			careful = clock + CAREFUL;
		}
		if (foes().stream().anyMatch(e -> gap(e) <= LONG_REACH && Prey.healableBeside(e))) {
			strict = clock + CAREFUL;
		}
		boolean ready = bag.wield(careful > clock, Mending.on() || strict > clock);
		boolean aimed = Controls.lookAt(player, foe.getBoundingBox().getCenter());
		boolean charged = player.getAttackStrengthScale(0.5f) >= 0.95f;
		if (tricks.on(Tricks.Kind.AURA) && ready && charged) {
			// The server does not ask where the player looks. The weakest goes first, so that there are fewer of them soon.
			foes().stream().filter(e -> gap(e) <= LONG_REACH && (!sweeps(e) || !Mending.on() && !Prey.healableBeside(e) && (alert > 0 || e instanceof Creeper))).min(Comparator.comparingDouble(LivingEntity::getHealth)).ifPresent(e -> {
				mc.gameMode.attack(player, e);
				if (e.getId() != hitId || e.getHealth() < hitHealth) {
					waiting = 0;
				}
				// Some things take no harm at all, and hitting those would go on for ever.
				hitId = e.getId();
				hitHealth = e.getHealth();
			});
		} else if (ready && charged) {
			// Never through a pet or a villager that stands in between.
			if (aimed && gap <= reach() && !(sweeps(foe) && (Mending.on() || Prey.healableBeside(foe))) && inFront(player, player.entityInteractionRange()) == foe
					&& terrain.clip(player.getEyePosition(), foe.getBoundingBox().getCenter()) == null) {
				KeyMapping.click(KeyMappingHelper.getBoundKeyOf(mc.options.keyAttack));
				waiting = 0;
			}
		} else if (gap < KEEP && !(foe instanceof RangedAttackMob) && roomBehind()) {
			controls.back = true;
		}
	}

	/** A sword also hits whatever stands beside the target: a villager, a friend, somebody's dog. */
	private boolean sweeps(LivingEntity target) {
		return player.getMainHandItem().is(ItemTags.SWORDS) && beside(target);
	}

	/** Somebody who is no enemy stands right beside this one. */
	private boolean beside(LivingEntity target) {
		if (Prey.healableBeside(target)) {
			return true;
		}
		if (Mending.on()) {
			// With some to spare, because by the time the blow lands they have moved on.
			return !terrain.level.getEntitiesOfClass(LivingEntity.class, target.getBoundingBox().inflate(2, 1, 2),
					e -> e != player && e != target && e.isAlive() && !(e instanceof Enemy && hostile(e))).isEmpty();
		}
		return terrain.level.getEntitiesOfClass(LivingEntity.class, target.getBoundingBox().inflate(1, 0.25, 1),
				e -> e != player && e != target && e.isAlive() && !player.isAlliedTo(e) && e.distanceToSqr(player) < 9 && !(e instanceof Enemy && hostile(e))).size() > 0;
	}

	private boolean roomBehind() {
		Vec3 look = player.getViewVector(1f);
		Vec3 back = new Vec3(-look.x, 0, -look.z);
		if (back.lengthSqr() < 1.0e-4) {
			return false;
		}
		BlockPos pos = BlockPos.containing(player.position().add(back.normalize().scale(0.9)).add(0, 0.2, 0));
		return terrain.passable(pos) && terrain.passable(pos.above()) && terrain.floor(pos.below());
	}

	/** Goes after something that is doing damage from further away. */
	private boolean chase(LivingEntity foe) {
		if (++chasing > CHASE_LIMIT) {
			return lose(foe);
		}
		bag.wield();
		if (!walker.active() || chasedTo == null || chasedTo.distSqr(foe.blockPosition()) > 9) {
			chasedTo = foe.blockPosition();
			walker.start(PathSearch.near(chasedTo), false, null);
		}
		// A mob may be shooting from outside the area the task normally keeps to.
		if (walkAnywhere() == Hands.Result.FAILED) {
			return lose(foe);
		}
		hurry();
		return true;
	}

	private boolean lose(LivingEntity foe) {
		ignored.put(foe.getId(), clock + ALERT_TICKS);
		rest = ALERT_TICKS;
		endChase();
		return false;
	}

	private void endChase() {
		walker.cancel();
		chasing = 0;
		waiting = 0;
		chasedTo = null;
		meeting = false;
	}

	/** Walking at this speed costs no hunger, which sprinting does. */
	private void hurry() {
		if (tricks.on(Tricks.Kind.PACE)) {
			controls.pace = Math.max(controls.pace, Tricks.RUN);
		} else {
			controls.sprint = controls.forward;
		}
	}

	private Hands.Result walkAnywhere() {
		Predicate<BlockPos> bounds = terrain.bounds;
		int drop = terrain.maxDrop;
		terrain.bounds = p -> true;
		terrain.maxDrop = Terrain.SAFE_DROP;
		Hands.Result result = walker.tick();
		terrain.bounds = bounds;
		terrain.maxDrop = drop;
		return result;
	}

	// ---- Getting away

	/** Fighting on would end badly: badly hurt, too many of them, or somebody shooting and nothing to hit back with. */
	private boolean outmatched(LivingEntity foe, List<LivingEntity> seen) {
		if (!bag.armed() && foe instanceof RangedAttackMob) {
			return true;
		}
		return player.getHealth() <= (seen.stream().filter(e -> gap(e) < FLEE_FROM).count() >= MANY ? TIRED : WEAK);
	}

	/**
	 * Away from one that does harm but belongs to somebody. That one may well come along, and going away from it for ever would be the end
	 * of all work. So after a few times it puts up with the blows, as long as it is not badly hurt.
	 */
	private boolean leave() {
		if (alert == 0 || !(attacker() instanceof LivingEntity e) || !e.isAlive() || e.distanceTo(player) >= CHASE || !spared(e)) {
			return false;
		}
		int times = flights.getOrDefault(e.getId(), 0);
		if (!running && times >= MAX_FLIGHTS) {
			if (told.add(e.getId())) {
				Pilot.trouble(mc, pest(e) + " keeps attacking me. I do not hit it, because " + (Prey.healable(e) ? "it can be healed" : "it seems to belong to somebody") + ". Please lead it away or shut it in.");
			}
			if (player.getHealth() > TIRED) {
				return false;
			}
		}
		boolean before = running;
		// The one that did it first, and away from the others of its kind as well.
		boolean away = flee(java.util.stream.Stream.concat(java.util.stream.Stream.of(e), near(FLEE_FROM).stream().filter(o -> o != e && Prey.healable(o))).toList());
		if (!before && running) {
			flights.put(e.getId(), times + 1);
		}
		return away;
	}

	private boolean flee(List<LivingEntity> from) {
		if (tired > 0) {
			return false;
		}
		if (!running || !walker.active()) {
			if (from.getFirst().distanceTo(player) > FLEE_FROM && alert == 0) {
				return false;
			}
			running = true;
			List<BlockPos> spots = from.stream().map(Entity::blockPosition).toList();
			walker.start(new PathSearch.Goal() {
				@Override
				public boolean reached(BlockPos pos) {
					return estimate(pos) == 0;
				}

				@Override
				public double estimate(BlockPos pos) {
					return spots.stream().mapToDouble(s -> Math.max(0, FLEE_TO - Math.sqrt(pos.distSqr(s)))).max().orElse(0) * 4.6;
				}
			}, false, null);
		}
		switch (walkAnywhere()) {
			case FAILED -> {
				// Nowhere to go, so fighting is the better chance.
				running = false;
				tired = ALERT_TICKS;
				return false;
			}
			case DONE -> {
				running = false;
				tired = ALERT_TICKS;
			}
			default -> { }
		}
		hurry();
		return true;
	}

	/** Lets a creeper come, but not up to the build, a chest or a bed. */
	private boolean meet(LivingEntity creeper) {
		if (++waiting > PATIENCE) {
			ignored.put(creeper.getId(), clock + FORGET);
			endChase();
			return false;
		}
		bag.wield();
		if (!meeting && !walker.active() && precious(terrain.feet())) {
			meeting = true;
			BlockPos from = creeper.blockPosition();
			walker.start(PathSearch.build(List.of(terrain.feet()), p -> p.distSqr(from) >= 25 && !precious(p)), false, null);
		}
		if (walker.active()) {
			walkAnywhere();
		} else {
			Controls.lookAt(player, creeper.getBoundingBox().getCenter());
		}
		return true;
	}

	/** An explosion here would do damage that matters. */
	private boolean precious(BlockPos pos) {
		for (BlockPos p : BlockPos.betweenClosed(pos.offset(-CLEAR_OF_BUILD, -1, -CLEAR_OF_BUILD), pos.offset(CLEAR_OF_BUILD, 2, CLEAR_OF_BUILD))) {
			if (site.test(p) || terrain.state(p).hasBlockEntity() || terrain.state(p).is(BlockTags.BEDS)) {
				return true;
			}
		}
		return false;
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
		boolean lastHit = creeper.getHealth() <= bag.damage() && gap(creeper) <= reach() && player.getAttackStrengthScale(0.5f) >= 0.8f && !creeper.isIgnited();
		if (!fleeing && (lastHit || creeper.getSwelling(1f) < 0.1f)) {
			return false;
		}
		if (cornered >= BACK_OFF.length) {
			return shield(creeper);
		}
		if (!fleeing || !walker.active()) {
			fleeing = true;
			endChase();
			walker.start(PathSearch.away(creeper.blockPosition(), BACK_OFF[cornered]), false, null);
		}
		if (walkAnywhere() == Hands.Result.FAILED && ++cornered >= BACK_OFF.length) {
			fleeing = false;
			return shield(creeper);
		}
		hurry();
		return true;
	}

	/** With no way out, a wall between the two: a creeper that sees nobody calms down, and full blocks stop most of the blast. */
	private boolean shield(Entity creeper) {
		if (bag.count(Bag::scaffold) == 0) {
			return false;
		}
		BlockPos feet = terrain.feet();
		Direction side = Direction.getApproximateNearest(creeper.getX() - player.getX(), 0, creeper.getZ() - player.getZ());
		Predicate<ItemStack> item = bag.filler();
		for (BlockPos cell : new BlockPos[] {feet.relative(side).above(), feet.relative(side)}) {
			if (!terrain.state(cell).canBeReplaced()) {
				continue;
			}
			Placer.Click click = hands.placer.find(player.position(), new Placer.Job(cell, null, item, Items.STONE, false), false);
			if (click != null) {
				if (hands.press(click, item, 0, hit -> true) == Hands.Result.DONE) {
					terrain.placed.add(cell.immutable());
				}
				return true;
			}
		}
		return false;
	}

	// ---- Dangerous places

	/** Out of lava, up for air, and off anything that burns or stings. */
	private boolean escape() {
		if (player.isInLava()) {
			BlockPos shore = null;
			BlockPos at = player.blockPosition();
			for (BlockPos p : BlockPos.betweenClosed(at.offset(-5, -1, -5), at.offset(5, 3, 5))) {
				if (terrain.passable(p) && terrain.passable(p.above()) && terrain.floor(p.below()) && (shore == null || p.distSqr(at) < shore.distSqr(at))) {
					shore = p.immutable();
				}
			}
			controls.jump = true;
			if (shore != null) {
				float yaw = Controls.yaw(Vec3.atBottomCenterOf(shore).subtract(player.position()), player.getYRot());
				controls.forward = Controls.turn(player, yaw, 0);
			}
			ashore = shore;
			shoreTicks = 0;
			shootUp(shore);
			return true;
		}
		if (ashore != null && !player.onGround() && ++shoreTicks < SHORE_LIMIT) {
			// Above the lava now. Without this it would come down in the same place.
			drift(ashore);
			return true;
		}
		ashore = null;
		if (breathe()) {
			return true;
		}
		if (douse()) {
			return true;
		}
		if (player.isInWall()) {
			return dig(BlockPos.containing(player.getEyePosition()));
		}
		DamageSource source = player.getLastDamageSource();
		if (stepping == 0 && player.hurtTime > 0 && source != null && STEP_AWAY.contains(source.getMsgId())) {
			stepping = 40;
			walker.start(PathSearch.away(terrain.feet(), 2), false, null);
		}
		if (stepping > 0) {
			stepping = walkAnywhere() == Hands.Result.BUSY ? stepping - 1 : 0;
			return stepping > 0;
		}
		return false;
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
			if (walkAnywhere() == Hands.Result.BUSY) {
				return true;
			}
			walker.cancel();
			seekAgain = player.tickCount + 40;
		}
		controls.jump = true;
		if (under) {
			shootUp(null);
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

	/** Rising in a liquid is left to the client, and so is how fast. */
	private void shootUp(BlockPos shore) {
		if (tricks.on(Tricks.Kind.LAVA)) {
			player.setDeltaMovement(player.getDeltaMovement().x, SHOOT_UP, player.getDeltaMovement().z);
			if (shore != null) {
				drift(shore);
			}
		}
	}

	private void drift(BlockPos to) {
		Vec3 way = Vec3.atBottomCenterOf(to).subtract(player.position());
		Vec3 flat = new Vec3(way.x, 0, way.z);
		if (tricks.on(Tricks.Kind.LAVA)) {
			Vec3 push = flat.length() > SHOOT_UP ? flat.normalize().scale(SHOOT_UP) : flat;
			player.setDeltaMovement(push.x, player.getDeltaMovement().y, push.z);
		}
	}

	/** Lava sets the player on fire for longer than it can live through. Water close by puts it out. */
	private boolean douse() {
		if (!player.isOnFire() || player.hasEffect(MobEffects.FIRE_RESISTANCE)) {
			dousing = false;
			return false;
		}
		if (!dousing) {
			BlockPos at = player.blockPosition();
			BlockPos water = null;
			for (BlockPos p : BlockPos.betweenClosed(at.offset(-WATER_NEAR, -3, -WATER_NEAR), at.offset(WATER_NEAR, 1, WATER_NEAR))) {
				if (terrain.water(p) && terrain.passable(p.above()) && (water == null || p.distSqr(at) < water.distSqr(at))) {
					water = p.immutable();
				}
			}
			if (water == null || clock < douseAt) {
				return false;
			}
			dousing = true;
			walker.start(PathSearch.at(water), false, null);
		}
		if (walkAnywhere() == Hands.Result.FAILED) {
			dousing = false;
			douseAt = clock + ALERT_TICKS;
			return false;
		}
		hurry();
		return true;
	}

	/** Sand or gravel came down on the head. It goes, whatever the task thinks of it. */
	private boolean dig(BlockPos pos) {
		Predicate<BlockPos> extra = terrain.extraBreakable;
		Predicate<BlockPos> forbidden = terrain.forbidden;
		terrain.extraBreakable = p -> true;
		terrain.forbidden = p -> false;
		Hands.Result result = hands.dig(pos);
		terrain.extraBreakable = extra;
		terrain.forbidden = forbidden;
		return result == Hands.Result.BUSY;
	}

	/** Looking an enderman in the eyes would make it attack. */
	void avertEyes() {
		if (controls.clickUse || controls.attack) {
			return;
		}
		Vec3 eye = player.getEyePosition();
		for (LivingEntity e : near(40)) {
			if (e instanceof Enderman man && !man.isCreepy()) {
				Vec3 to = man.getEyePosition().subtract(eye);
				if (player.getViewVector(1f).dot(to.normalize()) > 1 - 0.05 / to.length() && player.hasLineOfSight(man)) {
					player.setXRot(Math.min(90, player.getXRot() + 15));
					return;
				}
			}
		}
	}
}
