package schematicpilot;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Digs a staircase to a good height for the ore, then tunnels. It only goes for ore that is in view,
 * the same as a player would, rather than looking through walls.
 */
final class MineTask extends Task {
	/** Ore name to a good overworld height. Diamond and redstone stay just above the common lava level. */
	static final Map<String, Integer> HEIGHTS = Map.of("coal", 45, "copper", 48, "iron", 16, "lapis", 0, "gold", -16,
			"redstone", -53, "diamond", -53, "emerald", 100, "quartz", 15);
	private static final int VIEW = 14;
	private static final int TUNNEL_LENGTH = 48;
	private static final int TUNNEL_GAP = 4;
	private static final int STEP = 4;
	private static final int DETOUR = 6;
	private static final int MAX_DETOURS = 6;
	private static final int MAX_BARREN = 80;
	/** The same for ore, which can be far apart. Out in the open there is little to find, so every stretch there counts for more. */
	private static final int MAX_BARREN_ORE = 400;
	private static final int OPEN = 6;
	/** Shut in on all sides, it tries again this much higher up. */
	private static final int RISE = 7;
	/** Where all is dug out or a cave, it looks for rock this much further down, after so many stretches without any. */
	private static final int DROP = 5;
	private static final int MAX_DROPS = 3;
	private static final int HOLLOW = 20;
	private static final int FLING_LIMIT = 40;
	/** Places to look at for a way down a few blocks. When that is not enough there is water or lava under it, or nothing to stand on. */
	private static final int LOOK = 8000;
	private static final int MAX_RISES = 3;

	private final String ore;
	/** When digging for plain stone, the item to fill up on. Otherwise null. */
	private final String stone;
	/** What the ore gives, or the stone itself. */
	private final String item;
	private final int before;
	private final int wanted;
	private final Set<BlockPos> ignored = new HashSet<>();
	private final Integer height;
	private Direction heading;
	private Direction shift;
	private BlockPos target;
	private int mined;
	private int most;
	/** Stretches tunnelled since the last piece of stone or ore. */
	private int barren;
	private int tunnelled;
	private int failures;
	/** Segments left to tunnel before going back to the ore's height, so it does not return to the same dead end. */
	private int detour;
	private int detours;
	private int settle;
	/** Where it has already been, so that walking to and fro in a dead end does not count as getting on. */
	private final Set<BlockPos> been = new HashSet<>();
	private int rises;
	private int drops;
	/** The same as barren, without the way down. */
	private int hollow;
	/** How long it has been throwing things out. */
	private int flung;
	/** Where it looked for a way to another height from. */
	private BlockPos stairs;
	private int scanDelay;
	private boolean targetInReach;
	/** Other ores it takes along when they are in view, by name, or null. */
	private java.util.function.Predicate<String> also;
	/** Rock in reach on both sides of the tunnel and overhead, dug from where it stands. */
	private Set<BlockPos> around = Set.of();
	/** Where the server put back what it had dug, so that it goes on from there the ordinary way. */
	private BlockPos wide;
	private int begun;
	private int rocks;
	private int widening;
	/** Longer than this without a single block gone. */
	private static final int WIDEN_LIMIT = 200;
	private static final int AHEAD = 5;
	/** With several blocks at once it goes on without a stop for so long. */
	private static final int STRETCH = 12;
	private static final int SHORT_LOOK = 4000;
	/** So much rock on a stretch that there is no need to look for a better direction, and too little for one. */
	private static final int RICH = 54;
	private static final int POOR = 32;
	private static final int VEIN = 3;
	private static final int VEIN_LIMIT = 100;
	/** Is on such a stretch, and what it has dug on it for the sake of the stone. */
	private boolean tunnels;
	/** The same without the rock beside it, when it is ore that it looks for. */
	private boolean straight;
	private java.util.function.Predicate<BlockPos> lane;
	private static final int STAY_LIMIT = 40;
	/** What did not come out in that time. */
	private final Set<BlockPos> stuck = new HashSet<>();
	/** There was no way for a whole one, so it goes on in short steps for once. */
	private boolean stepwise;
	private final Set<BlockPos> chosen = new HashSet<>();
	private int broken;
	/** How long nothing of a vein has come out, and the ore that is left to the ordinary way. */
	private int idle;
	private final Set<BlockPos> slow = new HashSet<>();
	/** Ore dug from this vein that is not in the bag yet. */
	private int lying;
	/** As much as is wanted lies there already. */
	private boolean enough;

	MineTask(Pilot pilot, String ore, int wanted, String stone) {
		super(pilot);
		this.stone = stone;
		this.item = stone != null ? stone : Supply.ORES.entrySet().stream().filter(e -> e.getValue().equals(ore)).findFirst().orElseThrow().getKey();
		this.before = bag.count(s -> Bag.id(s).equals(item));
		bag.bare = s -> stone != null ? Terrain.id(s).equals(ore) : isOre(s);
		this.ore = ore;
		this.wanted = wanted;
		this.heading = terrain.player.getDirection();
		this.shift = heading.getClockWise();
		this.height = terrain.level.dimension() != Level.OVERWORLD ? null
				: stone == null ? HEIGHTS.get(ore) : Integer.valueOf(ore.equals("deepslate") ? deep(terrain.player.getBlockY()) : stoneHeight(terrain.player.getBlockY()));
	}

	MineTask with(java.util.function.Predicate<String> others) {
		also = others;
		return this;
	}

	/** Goes on at the height where it stopped last time. */
	private int deep(int y) {
		return y < -16 && y > -50 && !terrain.level.canSeeSky(terrain.feet()) ? y : -16;
	}

	/** Not into the deepslate, and no deeper when it is already in the tunnel from last time. */
	private int stoneHeight(int y) {
		if (!terrain.level.canSeeSky(terrain.feet())) {
			return y;
		}
		for (int down = 14; down >= 4 && y - 14 < 10; down--) {
			// Down in the lowlands there may be some left above the deepslate.
			if (Terrain.id(terrain.state(terrain.feet().below(down))).equals(ore)) {
				return y - down;
			}
		}
		return Math.max(y - 14, Math.min(y, 10));
	}

	private boolean isOre(BlockState state) {
		String id = Terrain.id(state);
		if (!id.endsWith("_ore")) {
			return false;
		}
		String kind = id.substring(0, id.length() - 4).replace("deepslate_", "").replace("nether_", "");
		return stone == null && kind.equals(ore) || also != null && also.test(kind) && bag.canHarvest(state);
	}

	private static boolean drop(ItemStack stack) {
		String id = Bag.id(stack);
		return id.startsWith("raw_") || Set.of("coal", "diamond", "emerald", "redstone", "lapis_lazuli", "quartz", "gold_nugget").contains(id)
				|| id.endsWith("_ore");
	}

	@Override
	String check() {
		if (bag.count(s -> Bag.id(s).endsWith("_pickaxe")) == 0) {
			return "You need a pickaxe in your inventory.";
		}
		return null;
	}

	@Override
	String status() {
		return "Mining " + ore + " " + mined + "/" + wanted + " (y " + terrain.player.getBlockY() + ")";
	}

	@Override
	void tick() {
		if (target != null) {
			mineTarget();
			return;
		}
		if (settle > 0) {
			settle--;
			return;
		}
		mined = bag.count(s -> Bag.id(s).equals(item)) - before;
		if (tunnels) {
			countBroken();
		}
		if (!around.isEmpty() && widen()) {
			return;
		}
		if (stone == null ? collect(MineTask::drop, terrain.farHand() ? 7 : 6) : mined < wanted && (collecting() || !walker.active()) && collect(s -> Bag.id(s).equals(stone) || drop(s), 4)) {
			return;
		}
		if (mined > most) {
			most = mined;
			barren = 0;
			hollow = 0;
		}
		if (mined >= wanted) {
			finish("Done: mined " + mined + " " + item + ".");
			return;
		}
		// The tunnel gives more rock than there is room for, and the build may want every kind of it.
		if (!bag.full()) {
			flung = 0;
		} else {
			// Back into the tunnel. Ahead it would walk over it and have it in the bag again.
			float back = heading.getOpposite().toYRot();
			if (!bag.tossJunk(back, s -> !drop(s) && !Bag.id(s).equals(stone)) && !bag.tossPlenty(back, s -> !Bag.id(s).equals(stone))) {
				finish("Inventory is full. Mined " + mined + " " + ore + " ore.");
				return;
			}
			if (++flung < FLING_LIMIT && terrain.player.onGround()) {
				return;
			}
		}
		if (bag.pickaxeLevel() < 0) {
			around = Set.of();
			finish(DigTask.WORN + ". Mined " + mined + " " + ore + " ore.");
			return;
		}
		if ((stone == null || also != null) && --scanDelay <= 0) {
			scanDelay = 8;
			target = visibleOre();
			if (target != null) {
				if (!bag.canHarvest(terrain.state(target))) {
					// It was good enough at the start.
					finish(DigTask.WORN + ". Found " + ore + " ore, but that needs a better one than is left.");
					return;
				}
				targetInReach = false;
				lying = 0;
				walker.cancel();
				return;
			}
		}
		if (walker.active()) {
			List<BlockPos> rock = tunnels ? rock() : List.of();
			if (tunnels && enough) {
				// Only picking up is left.
				tunnels = false;
				walker.cancel();
				settle = 4;
				return;
			}
			// What drops behind its back would stay there.
			boolean stay = rock.stream().anyMatch(p -> !pilot.far.asked(p) && along(p) <= 0);
			if (stay && ++widening > (pilot.far.underWay() ? WIDEN_LIMIT : STAY_LIMIT)) {
				List<BlockPos> left = rock.stream().filter(p -> along(p) <= 0).toList();
				Pilot.debug("goes on without " + left.size() + " blocks beside the tunnel, such as " + left.getFirst().toShortString() + ", at " + terrain.player.position()
						+ (terrain.player.onGround() ? "" : ", off the ground") + (bag.settled() ? "" : ", bag not settled") + (terrain.player.isUsingItem() ? ", using an item" : "")
						+ (pilot.far.underWay() ? ", one under way" : "") + ", " + rock.size() + " in all, holds " + Bag.id(terrain.player.getMainHandItem()));
				stuck.addAll(left);
				widening = 0;
				stay = false;
			}
			switch (walk(rock, stay)) {
				case DONE -> {
					tunnels = false;
					straight = false;
					arrived();
				}
				case FAILED -> {
					if (straight) {
						stepwise = true;
					} else {
						turn();
					}
					tunnels = false;
					straight = false;
				}
				default -> { }
			}
			return;
		}
		advance();
	}

	private boolean stretch(BlockPos feet) {
		if (tunnelled + STRETCH > TUNNEL_LENGTH) {
			return false;
		}
		tunnelled += STRETCH;
		// As much as three of the short steps.
		barren += 2;
		hollow += 2;
		Direction side = shift;
		lane = p -> Math.abs(p.getY() - feet.getY()) <= 1 && Math.abs((p.getX() - feet.getX()) * side.getStepX() + (p.getZ() - feet.getZ()) * side.getStepZ()) <= 1;
		straight = true;
		walker.start(PathSearch.at(feet.relative(heading, STRETCH)), true, null, LOOK);
		return true;
	}

	/** Around water and caves the way went up and down by five blocks, away from the rock beside it. A long stretch is a straight one or none. */
	private Hands.Result walk(List<BlockPos> rock, boolean stay) {
		var bounds = terrain.bounds;
		if (straight) {
			terrain.bounds = lane;
		}
		try {
			return walker.tick(rock, stay);
		} finally {
			terrain.bounds = bounds;
		}
	}

	private int along(BlockPos pos) {
		BlockPos feet = terrain.feet();
		return (pos.getX() - feet.getX()) * heading.getStepX() + (pos.getZ() - feet.getZ()) * heading.getStepZ();
	}

	private void countBroken() {
		for (BlockPos pos : pilot.far.takeGone()) {
			if (chosen.remove(pos)) {
				broken++;
				widening = 0;
			}
		}
	}

	/**
	 * Three blocks wide and three high instead of one and two, so one walk along the tunnel gives four times as much. All of it lies
	 * close enough to the middle to be picked up in passing. What it is about to leave behind comes first.
	 */
	private List<BlockPos> rock() {
		List<BlockPos> rock = new java.util.ArrayList<>();
		enough = false;
		if (terrain.player.isInWater() || bag.full()) {
			return rock;
		}
		BlockPos feet = terrain.feet();
		// What is still lying there counts as well, or it would dig far more than is wanted.
		int most = Math.min(wanted - mined, bag.room(Rules.item(item))) - Math.max(0, broken - mined);
		enough = most <= 0;
		for (int along = -2; along <= AHEAD; along++) {
			for (int y = 2; y >= 0; y--) {
				for (int across = -1; across <= 1; across++) {
					BlockPos pos = feet.relative(heading, along).relative(shift, across).above(y);
					if (!Terrain.id(terrain.state(pos)).equals(ore)) {
						continue;
					}
					if (pilot.far.asked(pos)) {
						most--;
					} else if (rock.size() < most && !(terrain.state(pos.above()).getBlock() instanceof net.minecraft.world.level.block.FallingBlock) && !walker.carries(pos) && !stuck.contains(pos) && pilot.far.sweeps(pos)) {
						rock.add(pos);
					}
				}
			}
		}
		chosen.addAll(rock);
		return rock;
	}

	private void mineTarget() {
		if (!isOre(terrain.state(target))) {
			detours = 0;
			// The rest of the vein goes along with it.
			lying += pilot.far.takeGone().size();
			List<BlockPos> rest = targetInReach && (also != null || lying < wanted - mined) ? vein() : List.of();
			target = rest.isEmpty() ? null : rest.getFirst();
			if (target != null) {
				return;
			}
			walker.cancel();
			idle = 0;
			settle = 10;
			scanDelay = 0;
			return;
		}
		if (!targetInReach) {
			if (!walker.active()) {
				boolean far = terrain.farHand() && landsHere(target);
				if (PathSearch.canReach(terrain, target, far)) {
					targetInReach = true;
				} else if (!approach(target, PathSearch.reach(terrain, List.of(target), far), true, Bag::scaffold)) {
					skipTarget();
				}
				return;
			}
			if (walker.tick() == Hands.Result.FAILED) {
				skipTarget();
			}
			return;
		}
		if (!slow.contains(target)) {
			List<BlockPos> vein = vein();
			int gone = pilot.far.takeGone().size();
			lying += gone;
			if (gone > 0) {
				idle = 0;
			}
			if (++idle > (pilot.far.underWay() ? WIDEN_LIMIT : VEIN_LIMIT)) {
				idle = 0;
				slow.add(target);
			} else if (!vein.isEmpty() || pilot.far.asked(target)) {
				pilot.far.sweep(vein);
				return;
			}
		}
		if (hands.dig(target) == Hands.Result.FAILED) {
			skipTarget();
		}
	}

	/** All of the vein that can be dug from here, the target first. Not more than is wanted, and nothing that would only drop into a hole. */
	private List<BlockPos> vein() {
		Set<BlockPos> vein = new java.util.LinkedHashSet<>();
		if (sweeps(target)) {
			vein.add(target);
		}
		for (BlockPos pos : BlockPos.betweenClosed(target.offset(-VEIN, -VEIN, -VEIN), target.offset(VEIN, VEIN, VEIN))) {
			if (also == null && vein.size() >= Math.max(1, wanted - mined - lying)) {
				break;
			}
			if (isOre(terrain.state(pos)) && !ignored.contains(pos) && sweeps(pos) && !terrain.holds(pos) && landsHere(pos) && inView(pos)) {
				vein.add(pos.immutable());
			}
		}
		return List.copyOf(vein);
	}

	private boolean sweeps(BlockPos pos) {
		return !(terrain.state(pos.above()).getBlock() instanceof net.minecraft.world.level.block.FallingBlock) && !slow.contains(pos)
				&& (pilot.far.asked(pos) || pilot.far.sweeps(pos));
	}

	/** What drops from it comes down about as high as the player stands. Over a hole it goes closer, as without the longer reach. */
	private boolean landsHere(BlockPos pos) {
		return terrain.groundWithin(pos, Terrain.SAFE_DROP + Math.max(0, pos.getY() - terrain.feet().getY()));
	}

	private void skipTarget() {
		ignored.add(target);
		target = null;
		walker.cancel();
	}

	private BlockPos visibleOre() {
		BlockPos feet = terrain.feet();
		Set<BlockPos> visible = new HashSet<>();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-VIEW, -VIEW, -VIEW), feet.offset(VIEW, VIEW, VIEW))) {
			if (isOre(terrain.state(pos)) && !ignored.contains(pos) && inView(pos)) {
				visible.add(pos.immutable());
			}
		}
		return nearest(visible);
	}

	/** Exposed to open air and not hidden behind other blocks from where the player stands. */
	private boolean inView(BlockPos pos) {
		for (Direction side : Direction.values()) {
			BlockPos open = pos.relative(side);
			if (!terrain.passable(open)) {
				continue;
			}
			var face = net.minecraft.world.phys.Vec3.atCenterOf(pos).relative(side, 0.45);
			var hit = terrain.clip(terrain.player.getEyePosition(), face);
			if (hit == null || hit.getBlockPos().equals(pos)) {
				return true;
			}
		}
		return false;
	}

	private void advance() {
		BlockPos feet = terrain.feet();
		tunnels = false;
		straight = false;
		if (stone != null && ++barren > MAX_BARREN) {
			finish("I find no " + stone + " here. Mined " + mined + ".");
			return;
		}

		int level = height == null ? 0 : height + rises * RISE - drops * DROP;
		if (stone == null) {
			barren += terrain.level.canSeeSky(feet) ? OPEN : 1;
			if (barren > MAX_BARREN_ORE) {
				finish("I find no " + ore + " ore here. Mined " + mined + ".");
				return;
			}
		}
		if (height != null && Math.abs(feet.getY() - level) > 2 && failures < 4 && detour == 0 && (level < feet.getY() || rock(feet, level))) {
			int step = Math.clamp(level - feet.getY(), -STEP, STEP);
			// Shut in, the only way on may be straight up.
			walker.start(PathSearch.height(feet.getY() + step), true, rises > 0 ? Bag::scaffold : null, LOOK);
			stairs = feet.immutable();
			return;
		}
		if (stone != null && height != null && ++hollow > HOLLOW && drops < MAX_DROPS && height - (drops + 1) * DROP >= (ore.equals("deepslate") ? -58 : 8)) {
			drops++;
			hollow = 0;
			Pilot.debug("nothing left at this height, so on to y " + (height - drops * DROP));
			return;
		}
		if (stone != null && failures == 0) {
			tunnels = walker.far != null && !stepwise && !feet.equals(wide) && !bag.full() && worthwhile(feet);
			if (!tunnels) {
				face(feet);
			}
			// All that it has dug so far has been picked up or is lost.
			broken = mined;
			chosen.clear();
			pilot.far.takeGone();
			if (tunnels) {
				widening = 0;
				if (stretch(feet)) {
					return;
				}
				tunnels = false;
			}
			around = beside(feet);
			if (!around.isEmpty()) {
				widening = 0;
				begun = terrain.player.tickCount;
				rocks = around.size();
				return;
			}
		}
		if (tunnelled >= TUNNEL_LENGTH) {
			tunnelled = 0;
			heading = heading.getOpposite();
			walker.start(PathSearch.at(feet.relative(shift, TUNNEL_GAP)), true, null);
			return;
		}
		if (stone == null && failures == 0 && !stepwise && walker.far != null && stretch(feet)) {
			return;
		}
		tunnelled += STEP;
		if (failures < 4) {
			// There are three more directions, and after those anywhere further on will do.
			walker.start(PathSearch.at(feet.relative(heading, STEP)), true, null, walker.far == null ? 0 : SHORT_LOOK);
		} else {
			// In a cave the exact spot can be open air, so anywhere further on will do.
			walker.start(PathSearch.ahead(feet, heading, STEP), true, Bag::scaffold);
		}
	}

	/**
	 * Three blocks wide and three high instead of one and two, so one walk along the tunnel gives four times as much. All of it lies
	 * close enough to the middle to be picked up in passing.
	 */
	private Set<BlockPos> beside(BlockPos feet) {
		if (!pilot.far.on() || !terrain.player.onGround() || bag.full() || feet.equals(wide)) {
			return Set.of();
		}
		Set<BlockPos> rock = new java.util.LinkedHashSet<>();
		int most = Math.min(wanted - mined, bag.room(Rules.item(item)));
		for (int along = 0; along <= AHEAD; along++) {
			for (int y = 2; y >= 0; y--) {
				for (int across = -1; across <= 1; across++) {
					BlockPos pos = feet.relative(heading, along).relative(shift, across).above(y);
					if (rock.size() < most && diggable(pos)) {
						rock.add(pos);
					}
				}
			}
		}
		return rock;
	}

	private boolean diggable(BlockPos pos) {
		return Terrain.id(terrain.state(pos)).equals(ore) && pilot.far.can(pos)
				&& !(terrain.state(pos.above()).getBlock() instanceof net.minecraft.world.level.block.FallingBlock);
	}

	private boolean widen() {
		if (around.removeIf(p -> !diggable(p))) {
			widening = 0;
		}
		if (around.isEmpty() || ++widening > WIDEN_LIMIT || !pilot.far.tick(around)) {
			Pilot.debug("dug " + (rocks - around.size()) + " of " + rocks + " beside the tunnel in " + (terrain.player.tickCount - begun) + " ticks with " + Bag.id(terrain.player.getMainHandItem()));
			if (widening > WIDEN_LIMIT) {
				Pilot.debug("no more digging to the sides here, " + around.size() + " blocks came back");
				wide = terrain.feet();
			}
			around = Set.of();
			// Nobody else is waiting for these.
			pilot.far.takeGone();
			return false;
		}
		return true;
	}

	/** It comes down in the same place every time, and in its own old tunnels there is nothing left to dig. So it turns to where the rock is. */
	private void face(BlockPos feet) {
		int most = solid(feet, heading);
		Direction best = heading;
		if (most >= STEP) {
			return;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int there = solid(feet, side);
			if (there > most) {
				most = there;
				best = side;
			}
		}
		if (best != heading) {
			heading = best;
			shift = heading.getClockWise();
			tunnelled = 0;
		}
	}

	/** In a small rock, or among its own old tunnels, it walked long stretches to and fro for next to nothing. Turns to where most is left. */
	private boolean worthwhile(BlockPos feet) {
		int most = rich(feet, heading);
		if (most >= RICH) {
			return true;
		}
		Direction best = heading;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int there = rich(feet, side);
			if (there > most) {
				most = there;
				best = side;
			}
		}
		if (most < POOR) {
			return false;
		}
		if (best != heading) {
			heading = best;
			shift = heading.getClockWise();
			tunnelled = 0;
		}
		return true;
	}

	/** What a stretch that way gives, 108 at the most. */
	private int rich(BlockPos feet, Direction side) {
		int count = 0;
		for (int along = 1; along <= STRETCH; along++) {
			for (int across = -1; across <= 1; across++) {
				for (int y = 0; y <= 2; y++) {
					if (Terrain.id(terrain.state(feet.relative(side, along).relative(side.getClockWise(), across).above(y))).equals(ore)) {
						count++;
					}
				}
			}
		}
		return count;
	}

	private int solid(BlockPos feet, Direction side) {
		int count = 0;
		for (int i = 1; i <= STEP; i++) {
			BlockPos pos = feet.relative(side, i);
			count += (Terrain.id(terrain.state(pos)).equals(ore) ? 1 : 0) + (Terrain.id(terrain.state(pos.above())).equals(ore) ? 1 : 0);
		}
		return count;
	}

	/** Whether the land around reaches up to this height. Where it doesn't, there is nothing to climb up to. */
	private boolean rock(BlockPos feet, int level) {
		for (int x = -16; x <= 16; x += 16) {
			for (int z = -16; z <= 16; z += 16) {
				if (terrain.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, feet.getX() + x, feet.getZ() + z) > level) {
					return true;
				}
			}
		}
		return false;
	}

	private void arrived() {
		stairs = null;
		stepwise = false;
		if (!been.add(terrain.feet()) && failures > 0) {
			return;
		}
		if (failures >= 4) {
			detour = DETOUR;
			if (++detours > MAX_DETOURS) {
				finish("I keep running into dead ends here. Mined " + mined + " " + ore + " ore. Try starting somewhere else.");
			}
		} else if (detour > 0) {
			detour--;
		}
		failures = 0;
	}

	/** Something is in the way, usually water, lava or a cave edge. Try another direction. */
	private void turn() {
		if (terrain.feet().equals(stairs)) {
			// Which way it faces makes no difference to that, so the same search three more times would only take time.
			failures = Math.max(failures, 3);
		}
		stairs = null;
		if (++failures > 8 && height != null && stone == null && rises < MAX_RISES) {
			rises++;
			failures = 0;
			detour = 0;
			Pilot.debug("shut in here, so on to y " + (height + rises * RISE));
		} else if (failures > 8) {
			finish("Blocked by water, lava or built blocks. Mined " + mined + " " + ore + " ore.");
			return;
		}
		heading = heading.getClockWise();
		shift = heading.getClockWise();
		tunnelled = 0;
		stepwise = false;
	}
}
