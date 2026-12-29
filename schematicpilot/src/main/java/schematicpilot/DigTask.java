package schematicpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Digs up blocks lying in the open, such as dirt, sand, stone and flowers, staying away from anything built. What comes in patches it
 * also gets out of the rock, once nothing more is to be had in the open.
 */
final class DigTask extends Task {
	private static final int CLOSE = 60;
	private static final int BUILT_NEAR = 3;
	private static final int MAX_MISSES = 15;
	private static final int LOW_AIR = 150;
	/** Looking in vain for a way to one block takes seconds. So the first look is a short one, and the next is for many places at once. */
	private static final int SHORT_LOOK = 4000;
	private static final int PLACES = 32;
	static final String WORN = "The pickaxe is worn out";
	/** Solid things that grow or lie about by themselves, but are not ground to dig through. */
	private static final Set<String> WILD = Set.of("bedrock", "pumpkin", "melon", "cactus", "bamboo", "brown_mushroom_block", "red_mushroom_block",
			"mushroom_stem", "bee_nest", "cocoa", "ice", "packed_ice", "blue_ice", "obsidian", "mangrove_roots", "muddy_mangrove_roots", "creaking_heart",
			"azalea", "flowering_azalea", "big_dripleaf", "pale_moss_block", "sculk", "turtle_egg", "sea_pickle", "amethyst_block", "budding_amethyst",
			"amethyst_cluster", "large_amethyst_bud", "medium_amethyst_bud", "small_amethyst_bud", "pointed_dripstone", "raw_iron_block", "raw_copper_block",
			"moss_carpet", "small_dripleaf", "big_dripleaf_stem", "sculk_sensor", "sculk_shrieker", "sculk_catalyst", "sculk_vein", "infested_stone", "infested_deepslate");

	private final String item;
	private final List<String> blocks;
	private final int wanted;
	private final int before;
	private final Set<BlockPos> skipped = new HashSet<>();
	private final List<BlockPos> found = new ArrayList<>();
	private BlockPos target;
	/** The target, and others that would do as well once there was no short way to it. */
	private Set<BlockPos> group = Set.of();
	private boolean wide;
	private boolean inReach;
	private int settle;
	private boolean scanned;
	/** Failures, and blocks that gave nothing, since the last item. */
	private int misses;
	private int most;
	/** Nothing is left on dry land, so take what lies under water too. */
	private boolean wet;
	private static final int NEAR = 5;
	private static final int SWEEP_LIMIT = 100;
	private static final int SLOW_LIMIT = 250;
	private static final int BY_HAND = 600;
	/** With a poor tool it picks up now and then what it has so far. */
	private static final int AT_A_TIME = 300;
	/** Is digging all around it at once, how many it has dug like that from here, and what it had before. */
	private boolean sweeping;
	private int taken;
	private int had;
	private int since;
	private boolean pause;
	private int idle;
	private int byHand;
	/** What it has dug lies further apart than from a single block. */
	private boolean spread;
	private final java.util.Map<BlockPos, Boolean> built = new java.util.HashMap<>();
	/** The patch it is digging its way to, where it has been, and how that is going. */
	private Veins.Patch patch;
	private final List<BlockPos> visited = new ArrayList<>();
	private boolean inside;
	private int legs;
	private int astray;
	private int patches;
	private static final int LEG = 5;
	private static final int STRETCH = 28;
	private static final int THERE = 5;
	private static final int MAX_LEGS = 80;
	private static final int MAX_ASTRAY = 4;
	private static final int MAX_PATCHES = 24;
	/** Flowers stand by themselves, far apart. */
	private static final int MAX_ABROAD = 200;
	private static final int LOOK = 8000;

	/** Where this comes from when it has flown there for it, or null. */
	private final Sources.Source source;

	DigTask(Pilot pilot, String item, int wanted) {
		this(pilot, item, wanted, null);
	}

	DigTask(Pilot pilot, String item, int wanted, Sources.Source source) {
		super(pilot);
		this.item = item;
		this.source = source;
		this.blocks = source != null ? List.of(source.block()) : Supply.DIGS.getOrDefault(item, List.of(item));		this.wanted = wanted;
		this.before = count();
		this.most = before;
		terrain.extraBreakable = p -> p.equals(target) || group.contains(p);
		if (source != null ? source.tool().equals("shears") : Supply.sheared(item)) {
			bag.sheared = s -> blocks.contains(Terrain.id(s));
		} else if (source != null ? source.tool().equals("silk") : Supply.SILK.containsKey(item)) {
			bag.silky = s -> blocks.contains(Terrain.id(s));
		} else {
			bag.bare = s -> blocks.contains(Terrain.id(s)) && !Terrain.id(s).equals(item);
		}
	}

	private boolean right(BlockState state) {
		return source != null ? source.fits(state) : blocks.contains(Terrain.id(state));
	}

	private int count() {		return bag.count(this::matches);
	}

	/** Gravel gives a flint now and then, and that is mostly what it is for. */
	private boolean welcome(ItemStack stack) {
		return matches(stack) || item.equals("gravel") && stack.is(net.minecraft.world.item.Items.FLINT);
	}

	private boolean matches(ItemStack stack) {
		return Bag.id(stack).equals(item);
	}

	@Override
	String status() {
		return "Gathering " + item + " " + Math.max(0, count() - before) + "/" + wanted + (patch == null ? "" : (plant() ? ", on my way to some at " : ", digging my way to a patch at ")
				+ patch.middle().toShortString());
	}

	@Override
	void tick() {
		if (terrain.player.isUnderWater() && terrain.player.getAirSupply() < LOW_AIR) {
			pilot.controls.jump = true;
		}
		if (lanes()) {
			return;
		}
		mowing = mow();
		if (target != null && mowing && (mown.contains(target) || pilot.far.asked(target) || !right(terrain.state(target)))) {
			// Goes along with all the rest around here.
			target = null;
			if (!collecting() && next == null) {
				walker.cancel();
			}
		}
		if (target != null) {
			dig();
			return;
		}
		if (settle > 0 && !mowing) {
			settle--;
			return;
		}
		if (!mowing) {
			next = null;
		}
		if ((patch == null || collecting() || next != null || !walker.active()) && (mowing && !collecting() ? glean() : collect(this::welcome, spread ? 9 : terrain.farHand() ? 6 : 5))) {
			return;
		}
		if (mowing) {
			if (!mown.isEmpty() || pilot.far.busy()) {
				return;
			}
			// What has not come by now lies somewhere it cannot be got at.
			taken = 0;
			had = count();
		}
		spread = false;
		if (count() > most) {
			most = count();
			misses = 0;
		} else if (misses > MAX_MISSES) {
			finish("I dig, but get no " + item + " here. Gathered " + (count() - before) + ".");
			return;
		}
		if (count() - before >= wanted) {
			finish("Done: gathered " + (count() - before) + " " + item + ".");
			return;
		}
		if (bag.full() && !bag.tossJunk(terrain.player.getYRot(), s -> !matches(s)) && !bag.tossPlenty(terrain.player.getYRot(), s -> !matches(s))) {
			finish("Inventory is full. Gathered " + (count() - before) + " " + item + ".");
			return;
		}
		if (found.isEmpty()) {
			if (inside || scanned && wet) {
				if (!seek()) {
					finish("No more " + item + (inside && !plant() ? " in the rock" : " in the open") + " here. Gathered " + (count() - before) + ".");
				}
				return;
			}
			if (scanned) {
				wet = true;
				scanned = false;
				misses = 0;
				terrain.wetBreakable = p -> p.equals(target) || group.contains(p);
				terrain.wade = true;
				return;
			}
			scan();
			scanned = true;
			return;
		}
		choose();
	}

	private boolean plant() {
		return source != null ? source.surface() : Veins.PLANTS.contains(blocks.getFirst()) || abroad();
	}

	/** Lies in the open somewhere further off, where it flies to. */
	private boolean abroad() {
		return Veins.OPEN.contains(blocks.getFirst()) && terrain.flies.getAsBoolean();
	}

	/** Digs its way to the next patch inside the ground, or walks to the next plants. Returns false when there are none, or no way to any. */
	private boolean seek() {
		if (source == null && !Veins.KINDS.contains(blocks.getFirst()) && !plant() && patch == null) {
			return false;
		}
		if (bag.pickaxeLevel() < 0 && !plant()) {
			finish(WORN + ". Gathered " + (count() - before) + " " + item + ".");
			return true;
		}
		if (!inside) {
			inside = true;
			wet = false;
			terrain.wetBreakable = p -> false;
			terrain.wade = false;
		}
		if (patch == null) {
			var allowed = terrain.extraBreakable;
			// Sugar cane is not ground to dig through on the way to something else, but here it is what it wants.
			terrain.extraBreakable = p -> true;
			java.util.function.Predicate<BlockPos> usable = p -> !skipped.contains(p) && !terrain.placed.contains(p) && terrain.mayBreak(p) && !nearBuilding(p);
			patch = ++patches > (source == null ? MAX_PATCHES : MAX_ABROAD) ? null : source == null ? Veins.best(terrain, blocks.getFirst(), wanted - (count() - before), usable, visited)
					: Veins.best(terrain, source, wanted - (count() - before), usable, visited);
			terrain.extraBreakable = allowed;
			legs = 0;
			astray = 0;
			sinking = false;
			nearest = Double.MAX_VALUE;
			vain = 0;
			Pilot.debug(patch == null ? "no patch of " + item + " around here" : "on to a patch of " + patch.blocks().size() + " " + item + " at " + patch.middle().toShortString()
					+ ", from " + terrain.feet().toShortString());
			return patch != null;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED && ++astray >= MAX_ASTRAY) {
				giveUpPatch();
			}
			return true;
		}
		BlockPos feet = terrain.feet();
		if (Math.sqrt(feet.distSqr(patch.middle())) <= THERE) {
			found.addAll(patch.blocks());
			visited.add(patch.middle());
			patch = null;
			shaft = null;
			misses = 0;
			return true;
		}
		if (++legs > MAX_LEGS || !plant() && stray(feet)) {
			giveUpPatch();
			return true;
		}
		if (!plant() && sink(feet)) {
			return true;
		}
		if (plant()) {
			walker.start(PathSearch.outside(PathSearch.closer(patch.middle(), Math.max(THERE - 1, Math.sqrt(feet.distSqr(patch.middle())) - (astray == 0 ? walker.stretch(patch.middle(), STRETCH) : STRETCH / (astray + 1.0)))), pilot.site), true, Bag::scaffold);
			return true;
		}
		// Shorter after a failure, and then it may climb as well. That gives more ways round water and caves.
		walker.start(PathSearch.toward(feet, patch.middle(), astray == 0 ? LEG : 2, THERE), true, astray == 0 ? null : Bag::scaffold, LOOK);
		return true;
	}

	/** Where it goes down, from dry land, when the patch lies far below. Nobody digs through the bottom of a lake. */
	private BlockPos shaft;
	private final Set<BlockPos> badShafts = new HashSet<>();
	private static final int DEEP = 12;
	private static final int SLACK = 8;
	private static final int SHAFT_NEAR = 64;
	private static final int DRY = 3;
	private static final int MAX_SHAFTS = 4;

	/** The nearest it has been to the patch, and how many legs ago. */
	private double nearest;
	private int vain;
	private static final int MAX_VAIN = 12;

	/**
	 * Whether it goes back and forth without coming any nearer. Water or a cave in the way sent it up and down beside one patch for
	 * minutes, until all its legs were used up. The way over the surface to a shaft does not count, that one leads away at first.
	 */
	private boolean stray(BlockPos feet) {
		if (shaft != null && !sinking) {
			vain = 0;
			nearest = Double.MAX_VALUE;
			return false;
		}
		double far = Math.sqrt(feet.distSqr(patch.middle()));
		if (far < nearest - 1) {
			nearest = far;
			vain = 0;
			return false;
		}
		return ++vain > MAX_VAIN;
	}

	/** On its way to and down the shaft. Returns false when it is deep enough, or there is no dry place. */
	private boolean sink(BlockPos feet) {
		// Once it is down there, a few steps up around something do not send it back to the shaft.
		if (feet.getY() - patch.middle().getY() <= (sinking ? DEEP + SLACK : DEEP) || badShafts.size() > MAX_SHAFTS) {
			return false;
		}
		if (shaft == null || astray >= MAX_ASTRAY - 1) {
			if (shaft != null) {
				badShafts.add(shaft);
				astray = 0;
			}
			sinking = false;
			shaft = shaft(feet, patch.middle());
			Pilot.debug("goes down to " + patch.middle().toShortString() + (shaft == null ? " from anywhere" : " from " + shaft.toShortString()));
			if (shaft == null) {
				if (terrain.liquid(feet) || terrain.liquid(feet.below())) {
					finish("There is no dry land here to go down to the " + item + " from. Gathered " + (count() - before) + ".");
					return true;
				}
				// From right here, then, and no more looking.
				badShafts.addAll(java.util.stream.IntStream.range(0, MAX_SHAFTS + 1).mapToObj(feet::above).toList());
				return false;
			}
		}
		sinking |= Math.hypot(feet.getX() - shaft.getX(), feet.getZ() - shaft.getZ()) <= 2;
		if (!sinking) {
			walker.start(PathSearch.closer(shaft, Math.max(1.5, Math.sqrt(feet.distSqr(shaft)) - (astray == 0 ? walker.stretch(shaft, STRETCH) : STRETCH / (astray + 1.0)))), true, Bag::scaffold);
			return true;
		}
		int down = Math.max(patch.middle().getY() + 2, feet.getY() - (astray == 0 ? LEG : 2));
		BlockPos under = patch.middle();
		double flat = Math.hypot(feet.getX() - under.getX(), feet.getZ() - under.getZ()) + ASIDE;
		// Down a hillside it would walk away from there, and then back up again.
		walker.start(new PathSearch.Goal() {
			@Override
			public boolean reached(BlockPos pos) {
				return pos.getY() <= down && Math.hypot(pos.getX() - under.getX(), pos.getZ() - under.getZ()) <= flat;
			}

			@Override
			public double estimate(BlockPos pos) {
				return Math.max(0, pos.getY() - down) * 25 + Math.max(0, Math.hypot(pos.getX() - under.getX(), pos.getZ() - under.getZ()) - flat);
			}
		}, true, astray == 0 ? null : Bag::scaffold, LOOK);
		return true;
	}

	/** On its way down from there. */
	private boolean sinking;
	private static final int ASIDE = 6;

	/** The top of dry land close to the way to the patch, or null when there is nothing but water. */
	private BlockPos shaft(BlockPos feet, BlockPos goal) {
		if (terrain.covered(feet) && badShafts.stream().noneMatch(b -> b.distSqr(feet) < 100) && dry(feet) && !nearBuilding(feet)) {
			// Already down in the rock. Up to the surface and down again somewhere else took a minute or two for every patch.
			return feet;
		}
		BlockPos best = null;
		double least = Double.MAX_VALUE;
		for (int x = -SHAFT_NEAR; x <= SHAFT_NEAR; x += 2) {
			for (int z = -SHAFT_NEAR; z <= SHAFT_NEAR; z += 2) {
				BlockPos column = feet.offset(x, 0, z);
				// Twice the way counts there, and a tunnel is slower than walking.
				double cost = Math.hypot(x, z) + 3 * Math.hypot(column.getX() - goal.getX(), column.getZ() - goal.getZ());
				if (cost >= least || !terrain.loaded(column)) {
					continue;
				}
				BlockPos top = column.atY(terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column.getX(), column.getZ()));
				cost += 3.0 * Math.max(0, top.getY() - goal.getY());
				if (cost >= least) {
					continue;
				}
				if (badShafts.stream().noneMatch(b -> b.distSqr(top) < 100) && dry(top) && !nearBuilding(top)) {
					best = top;
					least = cost;
				}
			}
		}
		return best;
	}

	private boolean dry(BlockPos top) {
		if (pilot.site.test(top)) {
			return false;
		}
		for (BlockPos pos : BlockPos.betweenClosed(top.offset(-DRY, -DRY, -DRY), top.offset(DRY, 0, DRY))) {
			if (terrain.liquid(pos)) {
				return false;
			}
		}
		for (int down = 1; down <= DRY; down++) {
			if (!terrain.floor(top.below(down)) || !terrain.natural(terrain.state(top.below(down)))) {
				return false;
			}
		}
		return true;
	}

	private void giveUpPatch() {
		shaft = null;
		Pilot.debug("no way to the patch at " + patch.middle().toShortString() + ", from " + terrain.feet().toShortString());
		visited.add(patch.middle());
		patch = null;
		walker.cancel();
	}

	private void scan() {
		built.clear();
		BlockPos feet = terrain.feet();
		int r = Supply.RADIUS;
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-r, -16, -r), feet.offset(r, 24, r))) {
			if (right(terrain.state(pos)) && (Supply.exposed(terrain, pos) || wet && Supply.wet(terrain, pos)) && !skipped.contains(pos)
					&& !(terrain.state(pos).is(BlockTags.LEAVES) && !terrain.natural(terrain.state(pos)))
					&& !terrain.forbidden.test(pos) && !terrain.placed.contains(pos)) {
				found.add(pos.immutable());
			}
		}
		found.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
	}

	/** The nearest one, taking high ones first so it never digs itself into a hole. */
	private void choose() {
		BlockPos feet = terrain.feet();
		found.removeIf(p -> skipped.contains(p) || !right(terrain.state(p)));
		target = found.stream().filter(p -> !terrain.underfoot(p)).limit(4000).min(order(feet)).orElse(null);
		if (target == null) {
			found.clear();
			return;
		}
		if (nearBuilding(target) || !terrain.mayBreak(target)) {
			skip();
			return;
		}
		inReach = false;
		group = Set.of(target);
		wide = false;
		walker.cancel();
	}

	private Comparator<BlockPos> order(BlockPos feet) {
		// Inside the rock there may be a whole pile of gravel on top, so that one comes from above.
		return Comparator.comparingDouble(p -> Math.sqrt(p.distSqr(feet)) + Math.max(0, feet.getY() - p.getY()) * 2.5 + (inside && Veins.loose(terrain, p) ? 6 : 0));
	}

	/** Blocks side by side are mostly just as far out of reach, so one of them stands for all. */
	private static BlockPos place(BlockPos pos) {
		return new BlockPos(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
	}

	/** No way. The first time it looks for a longer one, to any of the next places. */
	private void lost() {
		if (!wide) {
			wide = true;
			Set<BlockPos> next = new java.util.LinkedHashSet<>(List.of(target));
			Set<BlockPos> places = new HashSet<>(List.of(place(target)));
			for (BlockPos pos : found.stream().filter(p -> !terrain.underfoot(p)).limit(4000).sorted(order(terrain.feet())).toList()) {
				if (next.size() >= PLACES) {
					break;
				}
				if (!places.contains(place(pos)) && right(terrain.state(pos)) && terrain.mayBreak(pos) && !nearBuilding(pos)) {
					places.add(place(pos));
					next.add(pos);
				}
			}
			group = next;
			walker.start(PathSearch.reach(terrain, group), true, Bag::scaffold);
			return;
		}
		Pilot.debug("no way to any of " + group.size() + " places with " + item + ", from " + terrain.feet().toShortString());
		Set<BlockPos> places = new HashSet<>();
		group.forEach(p -> places.add(place(p)));
		found.stream().filter(p -> places.contains(place(p))).forEach(skipped::add);
		misses += MAX_MISSES / 2;
		miss();
	}

	/**
	 * Digs out all of it that is in reach, several blocks at once, and picks it up afterwards. Returns false when there is nothing
	 * to do like that.
	 */
	private boolean sweep() {
		if (wet || !pilot.far.on() || terrain.player.tickCount < byHand || terrain.player.isInWater()) {
			return false;
		}
		if (!sweeping) {
			sweeping = true;
			pilot.far.takeGone();
			taken = 0;
			had = count();
			idle = 0;
			since = terrain.player.tickCount;
			pause = false;
		}
		for (BlockPos pos : pilot.far.takeGone()) {
			idle = 0;
			taken++;
			pause |= terrain.player.tickCount - since > AT_A_TIME;
			uncovered(pos);
		}
		List<BlockPos> near = pause ? List.of() : near();
		if (near.isEmpty() && !pilot.far.busy()) {
			return false;
		}
		if (++idle > (pilot.far.underWay() ? SLOW_LIMIT : SWEEP_LIMIT)) {
			Pilot.debug("nothing dug for " + idle + " ticks, so by hand for now, " + near.size() + " blocks of " + item + " in reach");
			byHand = terrain.player.tickCount + BY_HAND;
			return false;
		}
		pilot.far.sweep(near);
		return true;
	}

	/** Far from home it is after large loads, so it digs whatever comes into reach while it walks from one thing it has dug to the next. */
	private boolean mowing;
	private List<BlockPos> mown = List.of();
	/** Each block takes a few ticks. Then it digs those first that stay in reach while it walks. */
	private boolean slow;
	/** Blocks dug since the last one that came into the bag. */
	private int fruitless;
	private static final int MAX_FRUITLESS = 150;

	private boolean mow() {
		mown = List.of();
		if (source == null || wet || sweeping || !pilot.far.on() || terrain.player.tickCount < byHand || terrain.player.isInWater() || pilot.wings.busy() || inside && !plant() && patch != null) {
			return false;
		}
		if (!mowing) {
			pilot.far.takeGone();
			taken = 0;
			had = count();
			idle = 0;
		}
		if (count() > most) {
			fruitless = 0;
		}
		for (BlockPos pos : pilot.far.takeGone()) {
			idle = 0;
			taken++;
			if (++fruitless > MAX_FRUITLESS / Math.min(1, source.each())) {
				misses = MAX_MISSES + 1;
			}
			uncovered(pos);
		}
		int now = terrain.player.tickCount;
		if (!terrain.player.onGround() || now - hands.dugAt <= 1 || now - pilot.far.routeAt <= 1) {
			// Whatever is in the way takes another tool, and there is only one in hand.
			idle = 0;
			if (now - hands.dugAt > 1 && now - pilot.far.routeAt > 1) {
				pilot.far.hold();
			}
			return true;
		}
		mown = near();
		if (mown.isEmpty()) {
			idle = 0;
			return true;
		}
		slow = !pilot.far.atOnce(mown.getFirst());
		if (++idle > (pilot.far.underWay() ? SLOW_LIMIT : SWEEP_LIMIT)) {
			Pilot.debug("nothing dug in passing for " + idle + " ticks, so by hand for now, " + mown.size() + " blocks of " + item + " in reach");
			byHand = terrain.player.tickCount + BY_HAND;
			mown = List.of();
			return false;
		}
		pilot.far.sweep(mown);
		return true;
	}

	// ---- In lanes ----

	/** A large load of ground that lies in the open goes in lanes: everything falls onto the way, and it never goes back for anything. */
	private Ground ground;
	private Lanes lanes;
	private boolean noLanes;
	private boolean listed;
	private final java.util.ArrayDeque<Ground.Square> squares = new java.util.ArrayDeque<>();
	private final Set<Ground.Square> cleared = new HashSet<>();
	private Ground.Square square;
	private BlockState kind;
	private int toolless;
	private BlockPos first;
	private int listedWith;
	/** When the last blocks went, those of a moment ago, and when something last came into the bag. */
	private final java.util.ArrayDeque<Integer> justGone = new java.util.ArrayDeque<>();
	private int lastGain;
	private int lastCount;
	private int still;
	private net.minecraft.world.phys.Vec3 stillAt = net.minecraft.world.phys.Vec3.ZERO;
	private static final int LARGE = 64;
	private static final int LEAST_IN_LANES = 48;
	private static final int LANES_NEAR = 96;
	private static final int STILL_LIMIT = 200;
	private static final int SURELY = 20;
	/** Mostly a drop shows up after this. */
	private static final int SHOWS_UP = 6;
	/** Nothing gained for so long, and it no longer counts on what lies ahead. */
	private static final int PATIENCE = 40;

	/** Returns true while it digs like that. */
	private boolean lanes() {
		if (noLanes || source == null || wet || !source.surface() || !terrain.level.dimensionType().hasSkyLight() || !pilot.far.on()) {
			return false;
		}
		int got = count() - before;
		if (lanes == null && (wanted - got < LARGE && square == null || inside || target != null)) {
			return false;
		}
		int now = terrain.player.tickCount;
		int room = bag.room(Rules.item(item));
		if (got >= wanted || room <= 0 && !bag.tossJunk(terrain.player.getYRot(), s -> !matches(s)) && !bag.tossPlenty(terrain.player.getYRot(), s -> !matches(s))) {
			return endLanes(null);
		}
		if (room <= 0) {
			return ++still <= STILL_LIMIT || endLanes("no room");
		}
		if (lanes == null) {
			return choosePatch(got);
		}
		// With lag a tool that changes slots can be gone for a moment. Without one the blocks would break and drop nothing.
		toolless = bag.canHarvest(kind) ? 0 : toolless + 1;
		if (toolless > SURELY) {
			return endLanes("no tool left for this");
		}
		if (count() != lastCount) {
			lastCount = count();
			lastGain = now;
			most = Math.max(most, lastCount);
		}
		int gone = pilot.far.takeGone().size();
		for (int i = 0; i < gone; i++) {
			justGone.add(now);
		}
		while (!justGone.isEmpty() && now - justGone.peek() > SHOWS_UP) {
			justGone.poll();
		}
		if (gone > 0 || terrain.player.position().distanceToSqr(stillAt) > 0.8) {
			stillAt = terrain.player.position();
			still = 0;
		} else if (++still > STILL_LIMIT) {
			return endLanes("nothing has moved for " + still + " ticks");
		}
		double each = Math.max(0.05, source.each());
		int coming = now - lastGain > PATIENCE ? 0 : lanes.ahead();
		int more = (int) Math.ceil((Math.min(room, wanted - got) - coming) / each) - justGone.size() - lanes.underWay();
		if (!lanes.tick(more)) {
			cleared.add(square);
			lanes = null;
			walker.cancel();
		}
		return true;
	}

	/** Something like a field of it close by. One look at a time, because each takes a while. */
	private boolean choosePatch(int got) {
		if (ground == null) {
			ground = new Ground(terrain, this::right);
			first = terrain.feet();
		}
		if (!listed) {
			listed = true;
			listedWith = got;
			squares.clear();
			ground.around(terrain.feet(), first, LANES_NEAR).stream().filter(s -> !cleared.contains(s)).forEach(squares::add);
			return true;
		}
		if (!squares.isEmpty()) {
			Ground.Square next = squares.poll();
			Ground.Patch found = ground.look(next);
			BlockPos sample = ground.sample(next);
			Lanes plan = sample == null ? null : Lanes.plan(pilot, ground, this::welcome, found, pilot.far.atOnce(sample));
			if (plan == null || plan.total() < LEAST_IN_LANES) {
				cleared.add(next);
				return true;
			}
			Pilot.debug("lanes at " + next + " with " + plan.total() + " " + item + " to begin with");
			square = next;
			kind = terrain.state(sample);
			lanes = plan;
			listed = false;
			still = 0;
			stillAt = terrain.player.position();
			lastGain = terrain.player.tickCount;
			lastCount = count();
			pilot.far.takeGone();
			justGone.clear();
			walker.cancel();
			return true;
		}
		listed = false;
		if (got > listedWith && !cleared.isEmpty()) {
			// The slopes that were left between the patches can go now.
			cleared.clear();
			return true;
		}
		return endLanes("no more fields of " + item + " around here");
	}

	private boolean endLanes(String why) {
		if (why != null) {
			Pilot.debug(why + ", so without lanes from here on");
		}
		if (lanes != null) {
			walker.cancel();
		}
		lanes = null;
		noLanes = true;
		found.clear();
		scanned = false;
		return false;
	}

	/** The drop it is on its way to. */
	private ItemEntity next;
	private int heading;
	/** Drops it has walked over, and when, and those it can't get to. */
	private final Map<Integer, Integer> touched = new HashMap<>();
	private final Set<Integer> lost = new HashSet<>();
	private static final int GLEAN = 8;
	/** Only then does the server let anybody pick something up, and so long it may take until that shows here. */
	private static final int RIPE = 11;
	private static final int TELLS = 40;
	private static final int HEADING = 100;

	/**
	 * Picks up in passing: over one drop to the next without waiting for any of them. Waiting for the answer each time took nine of
	 * ten ticks of a large load. Returns true while there is something to walk to.
	 */
	private boolean glean() {
		int now = terrain.player.tickCount;
		if (bag.room(Rules.item(item)) <= 0) {
			next = null;
			return false;
		}
		net.minecraft.world.phys.AABB body = terrain.player.getBoundingBox();
		List<ItemEntity> items = terrain.level.getEntitiesOfClass(ItemEntity.class, body.inflate(GLEAN, 5, GLEAN), e -> e.isAlive() && welcome(e.getItem()) && !lost.contains(e.getId()));
		net.minecraft.world.phys.AABB arms = body.inflate(0.9, 0.4, 0.9);
		for (ItemEntity e : items) {
			if (e.tickCount > RIPE && !fresh(e, now) && arms.intersects(e.getBoundingBox())) {
				touched.put(e.getId(), now);
			}
		}
		if (next != null && (!next.isAlive() || fresh(next, now))) {
			next = null;
		}
		if (next != null) {
			if (walker.active() && walker.tick() != Hands.Result.FAILED && ++heading < HEADING) {
				return true;
			}
			if (!walker.active() && next.tickCount <= RIPE) {
				return true;
			}
			lost.add(next.getId());
			next = null;
			walker.cancel();
		}
		next = items.stream().filter(e -> lies(e) && !fresh(e, now) && !lost.contains(e.getId()))
				.min(Comparator.comparingDouble(e -> Math.max(Math.hypot(e.getX() - terrain.player.getX(), e.getZ() - terrain.player.getZ()) + 2 * Math.abs(e.getY() - terrain.player.getY()), (RIPE - e.tickCount) * 0.25))).orElse(null);
		if (next == null) {
			// What still falls will lie here in a moment.
			return mown.isEmpty() && !pilot.far.busy() && items.stream().anyMatch(e -> !lies(e));
		}
		heading = 0;
		walker.start(PathSearch.near(rests(terrain, next)), true, bridge(), ITEM_NODES);
		return true;
	}

	/** Walked over just now. If it still lies there later, it has not been picked up. */
	private boolean fresh(ItemEntity e, int now) {
		Integer when = touched.get(e.getId());
		return when != null && now - when < TELLS;
	}

	/** What it can dig right now, the highest first, and not more than it wants. Not what it stands on, and nothing a layer deeper. */
	private List<BlockPos> near() {
		BlockPos feet = terrain.feet();
		int low = target == null || mowing ? feet.getY() - 1 : Math.min(target.getY(), feet.getY() - 1);
		int each = source != null ? Math.max(1, (int) source.each()) : item.equals("clay_ball") ? 4 : item.equals("glowstone_dust") ? 3 : 1;
		int lying = Math.max(0, taken * each - (count() - had));
		int most = (Math.min(wanted - (count() - before), bag.room(Rules.item(item))) - lying + each - 1) / each;
		List<BlockPos> near = new ArrayList<>();
		for (BlockPos at : BlockPos.betweenClosed(feet.getX() - NEAR, low, feet.getZ() - NEAR, feet.getX() + NEAR, feet.getY() + NEAR + 1, feet.getZ() + NEAR)) {
			if (!right(terrain.state(at))) {
				continue;
			}
			if (pilot.far.asked(at)) {
				most--;
			} else if (pilot.far.sweeps(at) && !skipped.contains(at) && !terrain.placed.contains(at) && !terrain.holds(at) && Supply.exposed(terrain, at)
					&& !(terrain.state(at.above()).getBlock() instanceof net.minecraft.world.level.block.FallingBlock) && !built.computeIfAbsent(at.immutable(), this::nearBuilding)) {
				near.add(at.immutable());
			}
		}
		if (slow && mowing) {
			BlockPos to = next == null ? feet : next.blockPosition();
			near.sort(Comparator.comparing((BlockPos p) -> !pilot.far.busyWith(p)).thenComparingDouble(p -> Math.sqrt(p.distSqr(to)) - p.getY()));
		} else {
			near.sort(Comparator.comparingInt((BlockPos p) -> -p.getY()).thenComparingDouble(p -> p.distSqr(feet)));
		}
		return near.size() <= most ? near : new ArrayList<>(near.subList(0, Math.max(0, most)));
	}

	/** Digging one block uncovers the ones behind it. */
	private void uncovered(BlockPos gone) {
		found.remove(gone);
		for (net.minecraft.core.Direction side : net.minecraft.core.Direction.values()) {
			BlockPos next = gone.relative(side);
			if (right(terrain.state(next)) && !found.contains(next) && !skipped.contains(next) && !terrain.forbidden.test(next)
					&& !terrain.placed.contains(next) && (wet ? Supply.wet(terrain, next) : Supply.exposed(terrain, next))) {
				found.add(next);
			}
		}
	}

	/** Blocks that do not occur in nature mean someone built here. */
	private boolean nearBuilding(BlockPos pos) {
		for (BlockPos p : BlockPos.betweenClosed(pos.offset(-BUILT_NEAR, -BUILT_NEAR, -BUILT_NEAR), pos.offset(BUILT_NEAR, BUILT_NEAR, BUILT_NEAR))) {
			if (built(terrain, p) && !right(terrain.state(p))) {
				return true;
			}
		}
		return false;
	}

	static boolean built(Terrain terrain, BlockPos p) {
		BlockState state = terrain.state(p);
		return !(state.isAir() || !state.getFluidState().isEmpty() || terrain.natural(state) || state.is(BlockTags.LOGS)
				|| state.is(BlockTags.LEAVES) || WILD.contains(Terrain.id(state)) || state.getCollisionShape(terrain.level, p).isEmpty()
				|| terrain.placed.contains(p));
	}

	/** Could not get at it. When that keeps happening, the rest is no better. */
	private void miss() {
		skip();
		if (++misses > MAX_MISSES) {
			finish("I cannot get to the " + item + " here. Gathered " + (count() - before) + ".");
		}
	}

	private void skip() {
		skipped.add(target);
		found.remove(target);
		target = null;
		walker.cancel();
	}

	private void dig() {
		if (inReach && sweep()) {
			return;
		}
		if (sweeping) {
			sweeping = false;
			if (taken > 0) {
				// The next one may be somewhere else entirely, and first it picks up what lies here.
				misses++;
				target = null;
				spread = true;
				settle = 6;
				return;
			}
		}
		if (right(terrain.state(target)) && !bag.canHarvest(terrain.state(target))) {
			// By hand it would break as well, but drop nothing.
			finish(WORN + ". Gathered " + (count() - before) + " " + item + ".");
			return;
		}
		if (!right(terrain.state(target))) {
			misses++;
			uncovered(target);
			target = null;
			settle = 4;
			return;
		}
		if (!inReach) {
			if (walker.active()) {
				if (walker.tick() == Hands.Result.FAILED) {
					lost();
				}
				return;
			}
			BlockPos near = group.stream().filter(p -> PathSearch.canReach(terrain, p)).findFirst().orElse(null);
			if (near != null) {
				target = near;
				inReach = true;
			} else if (!approach(target, PathSearch.reach(terrain, group), true, Bag::scaffold, wide ? 0 : SHORT_LOOK)) {
				miss();
			}
			return;
		}
		if (hands.dig(target) == Hands.Result.FAILED) {
			miss();
		}
	}
}