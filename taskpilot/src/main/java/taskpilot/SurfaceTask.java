package taskpilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Brings the player up to the surface: digs the rock overhead, jumps and puts a junk block underfoot, again and again. WayUp plans
 * the way. Every block is looked at once more right before it goes, so lava stays shut in whatever has changed since.
 */
final class SurfaceTask extends Task {
	private enum Stage { PLAN, GATHER, GO, OUT, CLOSE, WATCH, SHUT }

	/** Dug in one go before it climbs on, so that pickaxe and blocks don't change places at every step. */
	private static final int BATCH = 5;
	/** Slower than this for one block, and it climbs as soon as there is room for it. */
	private static final int SLOW = 25;
	/** Steps walked in one go. */
	private static final int WALK_LEG = 10;
	/** How long it takes until gravel begins to fall and is seen falling, without lag. */
	private static final int SETTLES = 8;
	private static final int EMPTY_LIMIT = 30;
	private static final int GATHER_LIMIT = 900;
	private static final int GATHERS = 6;
	private static final int SPARE = 4;
	private static final int SWIM_LIMIT = 700;
	private static final int DRY_LIMIT = 60;
	private static final int PLUG_LIMIT = 80;
	/** New plans without getting any higher. */
	private static final int TRIES = 14;
	private static final int STILL_LIMIT = 200;
	private static final int OUT_LIMIT = 120;
	private static final int CLOSE_LIMIT = 60;
	private static final int SHUT_LIMIT = 100;
	private static final int STEP_OUT = 5;
	/** From a place this close to the holes it can fill them. */
	private static final double CLOSING = 4.6;
	/** Under this much rock it closes itself in when it has to stop. */
	private static final int UNDERGROUND = 6;
	private static final double DOWN = -0.35;
	private static final int DEEP_LOOK = 6;

	private final LocalPlayer player;
	private final Keepout keepout;
	private final Set<BlockPos> avoid = new HashSet<>();
	/** Rock below the surface that it has opened. */
	private final Set<BlockPos> opened = new LinkedHashSet<>();
	private Stage stage = Stage.PLAN;
	private WayUp way;
	private WayUp.Reach reach = WayUp.Reach.NEAR;
	private boolean strict;
	private List<WayUp.Node> route = List.of();
	private int index;
	/** The last step of the part it is working on, or -1. */
	private int legEnd = -1;
	private boolean batch;
	private int looseAt = Integer.MIN_VALUE / 2;
	private int needed;
	private int gathering;
	private int gathers;
	private int empty;
	private int swimming;
	private int plugging;
	private int stageTicks;
	private int highest = Integer.MIN_VALUE;
	private int tries;
	private int lowest;
	private int target;
	private int clock;
	private int takeoff;
	private boolean over;
	/** Came up where there is no land. */
	private boolean sea;
	private boolean anywhere;
	private String why = "";
	private Digger benched;
	private Vec3 stillAt = Vec3.ZERO;
	private int still;
	private int slowest;
	private String kind;
	private int kindAt = -1;

	SurfaceTask(Pilot pilot) {
		super(pilot);
		player = terrain.player;
		keepout = new Keepout(terrain);
		if (pilot.tricks.on(Tricks.Kind.MANY)) {
			terrain.digger = new Digger(terrain, bag);
			terrain.digger.ahead = true;
		}
		walker.digAhead = true;
		terrain.wary = true;
		// Stacking blocks up in the open beside planks does them no harm. Only what is dug out can.
		terrain.forbidden = pos -> terrain.passable(pos) && !terrain.occupied(pos) ? WayUp.besideLava(terrain, pos) : closed(pos);
	}

	/** Never dug out, whoever asks. */
	private boolean closed(BlockPos pos) {
		return avoid.contains(pos) || WayUp.besideLava(terrain, pos) || WayUp.stays(terrain, keepout, pos);
	}

	@Override
	boolean keeps(BlockPos pos) {
		return closed(pos);
	}

	// ---- Start and end ----

	@Override
	String check() {
		if (terrain.nether()) {
			return "There is no surface in the Nether. This only works in the Overworld.";
		}
		if (terrain.level.dimension() == Level.END || !terrain.level.dimensionType().hasSkyLight() || terrain.level.dimensionType().hasCeiling()) {
			return "There is no surface to go to here. This only works in the Overworld.";
		}
		if (player.isPassenger()) {
			return "Get off what you are riding first.";
		}
		BlockPos feet = terrain.feet();
		if (WayUp.surface(terrain, feet, WayUp.lowest(terrain, feet)) && terrain.floor(feet.below())) {
			return "You are on the surface already.";
		}
		return null;
	}

	/** Heals and digs in like the jobs that take hours. But the player is sitting there, so once it is over nothing leaves the world. */
	@Override
	boolean longRunning() {
		return !over;
	}

	@Override
	void stopped() {
		over = true;
	}

	/** Up there it stays, whatever happens. */
	@Override
	float healthLimit() {
		return stage == Stage.WATCH ? 0 : -1;
	}

	@Override
	String status() {
		int y = player.getBlockY();
		return switch (stage) {
			case OUT, CLOSE -> "On the surface";
			case WATCH -> "On the surface, on guard until you move";
			case SHUT -> "Closing myself in";
			case GATHER -> "Going up (y " + y + "), digging some blocks to climb with";
			default -> "Going up (y " + y + (target > y ? ", about " + (target - y) + " to go" : "") + ")" + (stage == Stage.PLAN ? ", looking for a way" : "");
		};
	}

	/** Every tick, also while something else has the player's hands. */
	@Override
	void awake() {
		if (stage == Stage.WATCH && pilot.controls.steered(Minecraft.getInstance())) {
			finish("You're moving, so I leave the rest to you.");
		}
	}

	private void go(Stage next) {
		stage = next;
		stageTicks = 0;
		legEnd = -1;
		batch = false;
		walker.cancel();
		terrain.bounds = p -> true;
	}

	/** The way is not as it was, or it got somewhere else. */
	private void again(String reason) {
		Pilot.debug("planning again: " + reason + ", at " + player.position());
		go(Stage.PLAN);
	}

	private void refuse(BlockPos pos, String reason) {
		avoid.add(pos.immutable());
		again(reason + " " + Terrain.id(terrain.state(pos)) + " at " + pos.toShortString());
	}

	// ---- What it has ----

	private String kind() {
		if (kindAt != player.tickCount) {
			kindAt = player.tickCount;
			kind = WayUp.filler(bag);
		}
		return kind;
	}

	/** The most ordinary blocks go first. */
	private boolean filler(ItemStack stack) {
		return Bag.id(stack).equals(kind());
	}

	private int stock() {
		return bag.count(WayUp::filler);
	}

	private boolean canGather() {
		return !strict && (bag.canHarvest(Blocks.STONE.defaultBlockState()) || lies(WayUp::filler, 4))
				&& (bag.freeSlots() > 0 || bag.count(s -> WayUp.filler(s) && s.getCount() < s.getMaxStackSize()) > 0);
	}

	private int lag() {
		var info = player.connection.getPlayerInfo(player.getUUID());
		return info == null ? 0 : Math.clamp(info.getLatency() / 50, 0, 20);
	}

	// ---- Every tick ----

	@Override
	void tick() {
		clock++;
		stageTicks++;
		// Only for what happens here. Whoever fights or digs in meanwhile keeps away from water as usual.
		terrain.wet = true;
		try {
			work();
		} finally {
			terrain.wet = false;
		}
	}

	private void work() {
		if (stage == Stage.WATCH) {
			if (!terrain.level.isDarkOutside()) {
				finish("It's day again. You're on the surface at " + player.blockPosition().toShortString() + ".");
			}
			return;
		}
		watchDigger();
		if (stage != Stage.SHUT && stage != Stage.CLOSE && plug()) {
			return;
		}
		switch (stage) {
			case PLAN -> plan();
			case GATHER -> gather();
			case GO -> step();
			case OUT -> out();
			case CLOSE -> close();
			case SHUT -> shut();
			default -> { }
		}
		land();
	}

	private void plan() {
		if (!player.onGround() && !player.isInWater()) {
			return;
		}
		BlockPos feet = terrain.feet();
		if (way == null || !way.start().equals(feet)) {
			if (highest == Integer.MIN_VALUE && !bag.canHarvest(Blocks.STONE.defaultBlockState())) {
				pilot.say("I have no pickaxe, so I dig by hand. From deep down that takes very long.");
			}
			lowest = WayUp.lowest(terrain, feet);
			if (WayUp.surface(terrain, feet, lowest) && (terrain.floor(feet.below()) || reach != WayUp.Reach.NEAR && terrain.water(feet.below()))) {
				go(Stage.OUT);
				return;
			}
			if (feet.getY() > highest) {
				highest = feet.getY();
				tries = 0;
			}
			if (++tries > TRIES) {
				give("I don't get any further here.");
				return;
			}
			way = new WayUp(terrain, bag, keepout, avoid, feet, stock(), reach, !canGather());
		}
		switch (way.step()) {
			case FOUND -> {
				route = way.path();
				index = 1;
				target = WayUp.top(terrain, route.getLast().pos);
				String effort = way.report();
				way = null;
				int least = 0;
				StringBuilder text = new StringBuilder();
				for (WayUp.Node node : route) {
					least = Math.min(least, node.stock);
					if (node.move != WayUp.Move.UP && node.parent != null) {
						text.append(' ').append(node.move).append(" to ").append(node.pos.toShortString()).append(';');
					}
				}
				Pilot.debug("way up of " + route.size() + " from " + feet.toShortString() + " to " + route.getLast().pos.toShortString() + " with " + stock() + " blocks, least " + least + ", " + reach + ", " + effort + ":" + text);
				needed = least < 0 ? stock() - least + SPARE : 0;
				note();
				if (needed == 0) {
					go(Stage.GO);
				} else if (++gathers > GATHERS) {
					strict = true;
				} else {
					gathering = 0;
					go(Stage.GATHER);
				}
			}
			case FAILED -> {
				way = null;
				tries--;
				if (reach == WayUp.Reach.SEALS || reach == WayUp.Reach.FAR && terrain.mason == null) {
					give("There is no safe way up from here" + (avoid.isEmpty() ? "" : " any more") + ": lava, water or something built is in the way on all sides.");
				} else {
					reach = WayUp.Reach.values()[reach.ordinal() + 1];
				}
			}
			default -> { }
		}
	}

	private void give(String reason) {
		why = reason;
		go(Stage.SHUT);
	}

	/** What the way opens below the surface, to be able to close it up there. */
	private void note() {
		for (WayUp.Node node : route) {
			for (BlockPos pos : new BlockPos[] {node.pos, node.pos.above()}) {
				if (!terrain.passable(pos) && !terrain.water(pos) && pos.getY() < WayUp.top(terrain, pos)) {
					opened.add(pos);
				}
			}
		}
	}

	// ---- Going ----

	private void step() {
		if (index >= route.size()) {
			go(Stage.PLAN);
			return;
		}
		WayUp.Node next = route.get(index);
		switch (next.move) {
			case UP -> {
				if (legEnd < 0) {
					legEnd = index;
					while (legEnd + 1 < route.size() && route.get(legEnd + 1).move == WayUp.Move.UP) {
						legEnd++;
					}
				}
				rise(route.get(legEnd).pos);
			}
			case SWIM -> swim(next.pos);
			default -> walk();
		}
	}

	private void done() {
		index = (legEnd < 0 ? index : legEnd) + 1;
		legEnd = -1;
		batch = false;
		swimming = 0;
		empty = 0;
		walker.cancel();
		terrain.bounds = p -> true;
	}

	/** Straight up in one column. */
	private void rise(BlockPos to) {
		BlockPos feet = terrain.feet();
		if (player.isInWater()) {
			// Something has leaked in.
			if (!stem(feet) && ++swimming > DRY_LIMIT) {
				again("water in the shaft");
			}
			return;
		}
		swimming = 0;
		if (player.onGround()) {
			takeoff = feet.getY();
			if (feet.equals(to)) {
				done();
				return;
			}
			if (feet.getX() != to.getX() || feet.getZ() != to.getZ() || feet.getY() > to.getY()) {
				again("not in the shaft");
				return;
			}
			if (digs(feet, to.getY() + 1, false)) {
				return;
			}
			if (stage != Stage.GO) {
				return;
			}
			if (!terrain.floor(feet.below()) && terrain.water(feet.below())) {
				// From on top of the water there is nothing to jump off.
				if (terrain.mason == null || !terrain.mason.lay(List.of(feet.below())) && !terrain.floor(feet.below())) {
					refuse(feet.below(), "nothing to stand on in");
				}
				return;
			}
			if (stock() == 0) {
				// What it has just dug is still coming down.
				if (++empty > EMPTY_LIMIT + lag()) {
					empty = 0;
					needed = SPARE;
					go(canGather() ? Stage.GATHER : Stage.PLAN);
				}
				return;
			}
			empty = 0;
		}
		if (!walker.active()) {
			if (!player.onGround()) {
				return;
			}
			// As far as it is open, and as there are blocks of one kind for.
			int most = Math.min(to.getY() - feet.getY(), bag.count(this::filler));
			int high = 1;
			while (high < most && terrain.passable(feet.above(high + 2))) {
				high++;
			}
			terrain.bounds = pos -> pos.getX() == to.getX() && pos.getZ() == to.getZ();
			walker.start(PathSearch.at(feet.above(high)), true, this::filler);
		}
		if (walker.tick() == Hands.Result.FAILED) {
			if (tries > 2) {
				avoid.add(feet.above());
			}
			again("cannot climb");
		}
	}

	/** Jumping costs most of the time, so it comes down again as soon as the block is there. */
	private void land() {
		Vec3 speed = player.getDeltaMovement();
		if (!pilot.tricks.on(Tricks.Kind.PACE) || stage != Stage.GO || index >= route.size() || route.get(index).move != WayUp.Move.UP || player.onGround()
				|| player.isInWater() || speed.y < DOWN) {
			return;
		}
		int level = (int) Math.floor(player.getY());
		BlockPos under = BlockPos.containing(player.getX(), level - 1, player.getZ());
		if (level == takeoff + 1 && player.getY() - level < 0.3 && terrain.floor(under)) {
			player.setDeltaMovement(speed.x, DOWN, speed.z);
		}
	}

	/**
	 * Digs out what is overhead, several blocks in one go. Gravel goes from the top down while there is still rock below it, so none of
	 * it comes down on the player. Returns true while the player has to stand still for that.
	 */
	private boolean digs(BlockPos feet, int top, boolean swims) {
		List<BlockPos> want = new ArrayList<>();
		for (BlockPos body : new BlockPos[] {feet.above(), feet}) {
			// Gravel that came down.
			if (!terrain.passable(body) && !terrain.liquid(body) && terrain.mayBreak(body)) {
				want.add(body);
			}
		}
		if (!want.isEmpty()) {
			dig(want);
			return true;
		}
		BlockPos head = feet.above(2);
		boolean shut = !terrain.passable(head) && !(swims && terrain.water(head));
		if (!shut && !batch) {
			return false;
		}
		if (coming(feet)) {
			looseAt = clock;
		}
		int most = batchSize(head);
		for (BlockPos pos = head; pos.getY() <= top && want.size() < most; pos = pos.above()) {
			if (swims && terrain.water(pos) || !reaches(pos)) {
				break;
			}
			if (terrain.passable(pos)) {
				continue;
			}
			if (WayUp.loose(terrain.state(pos.above())) && terrain.digger != null) {
				BlockPos up = pos.above();
				while (WayUp.loose(terrain.state(up.above())) && reaches(up.above())) {
					up = up.above();
				}
				if (want.isEmpty()) {
					if (!terrain.mayBreak(up)) {
						refuse(up, "gravel has to stay,");
						return true;
					}
					want.add(up);
					looseAt = clock;
				}
				break;
			}
			if (clock - looseAt <= SETTLES + lag()) {
				// There may be more on its way down.
				if (want.isEmpty()) {
					return true;
				}
				break;
			}
			List<BlockPos> wet = swims ? List.of() : wet(pos);
			if (!wet.isEmpty()) {
				if (want.isEmpty()) {
					seal(pos, wet);
					return true;
				}
				break;
			}
			if (!terrain.mayBreak(pos)) {
				if (want.isEmpty() && pos.equals(head)) {
					refuse(pos, "cannot open");
					return true;
				}
				break;
			}
			want.add(pos);
		}
		if (want.isEmpty()) {
			batch = false;
			return shut;
		}
		batch = true;
		dig(want);
		return true;
	}

	private int batchSize(BlockPos pos) {
		if (terrain.digger == null) {
			return 1;
		}
		var state = terrain.state(pos);
		double full = Math.max(0, state.getDestroySpeed(terrain.level, pos)) * (bag.canHarvest(state) ? 30 : 100) / bag.toolSpeed(state);
		return Digger.each(full) > SLOW ? 1 : BATCH;
	}

	private boolean reaches(BlockPos pos) {
		return terrain.digger != null ? terrain.digger.reaches(pos) : PathSearch.canReach(terrain, pos, false);
	}

	private boolean coming(BlockPos feet) {
		return !terrain.level.getEntitiesOfClass(FallingBlockEntity.class, new AABB(feet).expandTowards(0, 16, 0)).isEmpty();
	}

	private void dig(List<BlockPos> want) {
		BlockPos first = want.getFirst();
		if (still == STILL_LIMIT / 2) {
			Pilot.debug("no progress with " + want.size() + " from " + Terrain.id(terrain.state(first)) + " at " + first.toShortString() + ", holding " + Bag.id(player.getMainHandItem())
					+ (terrain.digger == null ? "" : ", " + terrain.digger.can(first) + " " + terrain.digger.reaches(first) + " " + terrain.digger.asked(first) + " " + terrain.digger.report()));
		}
		if (terrain.digger != null && terrain.digger.can(first) && terrain.digger.reaches(first)) {
			terrain.digger.want(want.stream().filter(pos -> terrain.digger.can(pos) && terrain.digger.reaches(pos)).toList());
		} else if (hands.dig(first) == Hands.Result.FAILED) {
			refuse(first, "cannot dig");
		}
	}

	/** Water and lava that would run in here once this block is gone, and what is in its place already. */
	private List<BlockPos> wet(BlockPos pos) {
		List<BlockPos> wet = new ArrayList<>();
		for (Direction side : Direction.values()) {
			BlockPos next = pos.relative(side);
			if (terrain.lava(next) || side != Direction.DOWN && terrain.liquid(next)) {
				wet.add(next);
			}
		}
		if (terrain.liquid(pos)) {
			wet.add(pos);
		}
		return wet;
	}

	/** The same for a step that leads through here, on foot or through shallow water. */
	private List<BlockPos> floods(BlockPos pos) {
		return terrain.passable(pos) || terrain.water(pos) ? new ArrayList<>() : wet(pos);
	}

	/** Puts blocks in the place of the liquid, through the rock that is still there. */
	private void seal(BlockPos pos, List<BlockPos> wet) {
		if (terrain.mason == null || bag.count(Bag::scaffold) == 0 || reach != WayUp.Reach.SEALS && wet.stream().anyMatch(terrain::lava)) {
			refuse(pos, "won't open");
			return;
		}
		terrain.placed.addAll(wet);
		if (!terrain.mason.lay(wet) && wet.stream().anyMatch(terrain::liquid)) {
			refuse(pos, "cannot close off");
		}
	}

	/** Closes the holes that water comes in by. Returns true while it is busy with that. */
	private boolean stem(BlockPos feet) {
		if (terrain.mason == null || bag.count(Bag::scaffold) == 0) {
			return false;
		}
		List<BlockPos> holes = new ArrayList<>();
		for (BlockPos pos = feet; pos.getY() <= feet.getY() + 3 && (terrain.passable(pos) || terrain.water(pos)); pos = pos.above()) {
			for (Direction side : Direction.Plane.HORIZONTAL) {
				if (terrain.liquid(pos.relative(side)) && terrain.state(pos.relative(side)).canBeReplaced()) {
					holes.add(pos.relative(side));
				}
			}
		}
		BlockPos lid = feet.above(3);
		if (terrain.liquid(lid)) {
			holes.add(lid);
		}
		terrain.placed.addAll(holes);
		return !holes.isEmpty() && terrain.mason.lay(holes);
	}

	/** Lava that has got to where it could reach the player goes before everything else. */
	private boolean plug() {
		BlockPos feet = terrain.feet();
		Set<BlockPos> hot = new LinkedHashSet<>();
		for (BlockPos pos = feet; pos.getY() <= feet.getY() + DEEP_LOOK; pos = pos.above()) {
			if (terrain.lava(pos)) {
				hot.add(pos);
				break;
			}
			if (!terrain.passable(pos) && !terrain.water(pos)) {
				break;
			}
			for (Direction side : Direction.Plane.HORIZONTAL) {
				if (terrain.lava(pos.relative(side))) {
					hot.add(pos.relative(side));
				}
			}
		}
		if (hot.isEmpty()) {
			plugging = 0;
			return false;
		}
		if (player.isInLava() || terrain.mason == null || bag.count(Bag::scaffold) == 0 || ++plugging > PLUG_LIMIT) {
			return false;
		}
		if (plugging == 1) {
			Pilot.debug("lava at " + hot.iterator().next().toShortString() + ", closing it off");
		}
		walker.cancel();
		terrain.placed.addAll(hot);
		return terrain.mason.lay(hot);
	}

	/** Out on top of the water, and first through the ground below it. */
	private void swim(BlockPos to) {
		BlockPos feet = terrain.feet();
		boolean up = player.getY() > to.getY() - 0.95 && !player.isUnderWater();
		if (up && (player.onGround() || swimming > SWIM_LIMIT / 4)) {
			done();
			return;
		}
		if (player.isInWater()) {
			swimming++;
			pilot.controls.jump = true;
		} else if (player.onGround()) {
			if (feet.getX() != to.getX() || feet.getZ() != to.getZ()) {
				again("not below the water");
			} else if (walker.center(feet, 0.2) && !digs(feet, to.getY(), true)) {
				// It is open, so the water should be here in a moment.
				swimming += SWIM_LIMIT / 100;
			}
		}
		if (swimming > SWIM_LIMIT) {
			swimming = 0;
			avoid.add(to);
			again("didn't come up");
		}
	}

	/** Sideways, or on stairs. */
	private void walk() {
		BlockPos from = route.get(index - 1).pos;
		if (legEnd < 0) {
			if (!player.onGround() && !player.isInWater()) {
				return;
			}
			if (!terrain.feet().equals(from)) {
				again("not where the way goes on");
				return;
			}
			List<BlockPos> cells = cells(from, route.get(index));
			for (BlockPos pos : cells) {
				List<BlockPos> wet = floods(pos);
				wet.removeIf(next -> next.equals(from) || next.equals(from.above()));
				if (!wet.isEmpty()) {
					seal(pos, wet);
					return;
				}
			}
			legEnd = index;
			while (legEnd + 1 < route.size() && legEnd - index < WALK_LEG && walks(route.get(legEnd + 1)) && cells(route.get(legEnd).pos, route.get(legEnd + 1)).stream()
					.allMatch(pos -> floods(pos).isEmpty())) {
				legEnd++;
			}
			Set<Long> columns = new HashSet<>();
			for (int i = index - 1; i <= legEnd; i++) {
				columns.add(route.get(i).pos.atY(0).asLong());
			}
			terrain.bounds = pos -> columns.contains(pos.atY(0).asLong());
			walker.start(PathSearch.at(route.get(legEnd).pos), true, null);
		}
		switch (walker.tick()) {
			case DONE -> done();
			case FAILED -> {
				cells(from, route.get(index)).stream().filter(pos -> !terrain.passable(pos)).forEach(avoid::add);
				avoid.add(route.get(index).pos);
				again("no way through");
			}
			default -> { }
		}
	}

	private static boolean walks(WayUp.Node node) {
		return node.move == WayUp.Move.SIDE || node.move == WayUp.Move.CLIMB || node.move == WayUp.Move.DROP;
	}

	/** What has to be open for a step. */
	private static List<BlockPos> cells(BlockPos from, WayUp.Node node) {
		BlockPos to = node.pos;
		return switch (node.move) {
			case CLIMB -> List.of(from.above(2), to.above(), to);
			case DROP -> List.of(to.atY(from.getY() + 1), to.atY(from.getY()));
			default -> List.of(to.above(), to);
		};
	}

	// ---- Blocks to climb with ----

	/** Digs into the walls around it until it has enough. */
	private void gather() {
		if (stock() >= needed) {
			go(Stage.PLAN);
			return;
		}
		if (++gathering > GATHER_LIMIT || !canGather()) {
			strict = gathering > GATHER_LIMIT || strict;
			go(Stage.PLAN);
			return;
		}
		if (walker.active() && collect(WayUp::filler, 5)) {
			return;
		}
		if (!player.onGround()) {
			return;
		}
		int lying = lying(WayUp::filler, 5, 3);
		if (stock() + lying < needed) {
			BlockPos feet = terrain.feet();
			List<BlockPos> walls = new ArrayList<>();
			for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-3, 0, -3), feet.offset(3, 2, 3))) {
				if ((pos.getX() != feet.getX() || pos.getZ() != feet.getZ()) && !terrain.passable(pos) && terrain.mayBreak(pos) && WayUp.gives(bag, terrain.state(pos))
						&& wet(pos).isEmpty() && !WayUp.loose(terrain.state(pos.above())) && beside(pos) && reaches(pos)) {
					walls.add(pos.immutable());
				}
			}
			if (!walls.isEmpty()) {
				walls.sort(Comparator.comparingDouble(pos -> pos.distToCenterSqr(player.position())));
				dig(walls.subList(0, Math.min(walls.size(), Math.min(BATCH, needed - stock() - lying))));
				return;
			}
		}
		if (!collect(WayUp::filler, 5) && lying == 0) {
			strict = true;
			go(Stage.PLAN);
		}
	}

	/** Next to an open space, so that what drops can be fetched. */
	private boolean beside(BlockPos pos) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (terrain.passable(pos.relative(side))) {
				return true;
			}
		}
		return false;
	}

	// ---- Up there ----

	private void out() {
		BlockPos feet = terrain.feet();
		if (stageTicks == 1) {
			target = 0;
			reach = WayUp.Reach.NEAR;
			terrain.bounds = pos -> PathSearch.flat(pos, feet) <= STEP_OUT + 3;
			List<BlockPos> holes = opened.stream().filter(pos -> terrain.passable(pos) && pos.getY() >= WayUp.top(terrain, pos)).toList();
			stepOut(feet, pos -> holes.stream().allMatch(hole -> Digger.distance(Vec3.atBottomCenterOf(pos).add(0, player.getEyeHeight(), 0), hole) < CLOSING));
			anywhere = false;
		}
		if (stageTicks < OUT_LIMIT && walker.active()) {
			switch (walker.tick()) {
				case BUSY -> {
					return;
				}
				case FAILED -> {
					if (!anywhere) {
						// Out of the way matters more than a closed hole.
						anywhere = true;
						stepOut(feet, pos -> true);
						return;
					}
				}
				default -> { }
			}
		}
		go(Stage.CLOSE);
	}

	private void stepOut(BlockPos feet, Predicate<BlockPos> good) {
		walker.start(PathSearch.within(pos -> !pos.equals(feet) && PathSearch.flat(pos, feet) <= STEP_OUT && solid(pos) && good.test(pos), feet), false, null);
	}

	/** Firm ground that was there before, with nothing dangerous around. */
	private boolean solid(BlockPos pos) {
		BlockPos below = pos.below();
		return terrain.passable(pos) && terrain.passable(pos.above()) && terrain.floor(below) && !opened.contains(below) && !terrain.placed.contains(below)
				&& Terrain.ground(terrain.state(below)) && !WayUp.loose(terrain.state(below)) && WayUp.surface(terrain, pos, lowest) && !terrain.besideLava(pos) && !terrain.risky(pos);
	}

	/** Fills in what it has opened on the last steps. */
	private void close() {
		List<BlockPos> holes = new ArrayList<>();
		for (BlockPos pos : opened) {
			if ((terrain.passable(pos) || terrain.liquid(pos)) && terrain.state(pos).canBeReplaced() && !player.getBoundingBox().intersects(new AABB(pos))) {
				holes.add(pos);
			}
		}
		BlockPos below = terrain.feet().below();
		if (!terrain.floor(below) && terrain.water(below)) {
			sea = true;
			holes.add(0, below);
		}
		int blocks = bag.count(Bag::scaffold);
		boolean open = !holes.isEmpty() && blocks == 0;
		if (holes.size() > blocks) {
			// Not enough for all of it, so what is open to the sky comes first.
			holes.sort(Comparator.comparingInt((BlockPos pos) -> pos.getY()).reversed());
			holes = holes.subList(0, blocks);
		}
		if (terrain.mason != null && blocks > 0 && !holes.isEmpty() && stageTicks < CLOSE_LIMIT && terrain.mason.lay(holes)) {
			return;
		}
		String text = "You're on the surface at " + player.blockPosition().toShortString() + (sea ? ", out on the water, because there was no land near enough" : "") + ". That took "
				+ Math.max(1, clock / 20) + " seconds." + (open ? " I had no blocks left to close the hole behind me, so mind your step." : "");
		if (terrain.level.getDifficulty() != Difficulty.PEACEFUL && terrain.level.isDarkOutside()) {
			pilot.say(text + " It's night, so I stay on guard until you move or press the stop key.");
			go(Stage.WATCH);
		} else {
			finish(text);
		}
	}

	/** No way up. Closes the space around the player, so that nothing can get in, and says why. */
	private void shut() {
		BlockPos feet = terrain.feet();
		boolean deep = WayUp.top(terrain, feet) - feet.getY() >= UNDERGROUND;
		List<BlockPos> gaps = new ArrayList<>();
		for (BlockPos body : new BlockPos[] {feet, feet.above()}) {
			for (Direction side : Direction.Plane.HORIZONTAL) {
				gaps.add(body.relative(side));
			}
		}
		gaps.add(feet.above(2));
		gaps.removeIf(pos -> !terrain.passable(pos) && !terrain.liquid(pos) || !terrain.state(pos).canBeReplaced());
		if (deep && !gaps.isEmpty() && terrain.mason != null && stageTicks < SHUT_LIMIT) {
			if (!player.onGround() || !walker.center(feet, 0.15) || bag.count(Bag::scaffold) > 0 && terrain.mason.lay(gaps)) {
				return;
			}
		}
		finish(why + " You are at " + player.blockPosition().toShortString() + (deep && gaps.isEmpty() ? ", in a closed space." : "."));
	}

	/** The net below the digger, as in CalciteTask: when nothing moves any more it goes on the old way, one block at a time. */
	private void watchDigger() {
		Set<BlockPos> gone = terrain.digger == null ? Set.of() : terrain.digger.takeGone();
		boolean stepped = (player.onGround() || player.isInWater()) && player.position().distanceToSqr(stillAt) > 0.8;
		if (stepped) {
			stillAt = player.position();
		}
		if (stepped || !gone.isEmpty() || stage == Stage.PLAN) {
			still = 0;
			slowest = 0;
			if (benched != null) {
				terrain.digger = benched;
				benched = null;
			}
			return;
		}
		if (terrain.digger != null) {
			slowest = Math.max(slowest, Math.max(terrain.digger.takes(), hands.takes()));
		}
		if (++still >= STILL_LIMIT + slowest) {
			still = 0;
			if (terrain.digger != null) {
				Pilot.debug("nothing has moved for a while at " + terrain.feet() + ", " + stage + ", digging the old way");
				terrain.digger.stop();
				benched = terrain.digger;
				terrain.digger = null;
			} else if (stage == Stage.GO) {
				again("stuck");
			}
		}
	}
}
