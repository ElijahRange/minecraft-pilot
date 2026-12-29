package schematicpilot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Plans a route to a goal and walks it, digging or climbing where the route says so. */
final class Walker {
	private static final int NODES_AT_ONCE = 40;
	/** Longer than this in one tick and the game would stutter. */
	private static final long SEARCH_NANOS = 20_000_000;
	private static final int STUCK_TICKS = 60;
	private static final int MAX_REPLANS = 4;
	private static final int DOOR_WAIT = 12;
	private static final int CLOSE_LIMIT = 60;
	private static final int HELD_UP = 10;
	private static final int LOOSE_WAIT = 15;
	private static final int LONG_STRETCH = 7;
	private static final int LONG_LOOK = 100;
	private static final int HOIST_LIMIT = 40;
	/** So long it looks for a way that takes nothing the build needs, when there is nothing else to climb with. */
	private static final int SPARING_LOOK = 8000;
	/** How far from the middle of a block to stand to look over its edge. Sneaking stops the player at 0.8. */
	static final double LEAN = 0.72;

	private final Terrain terrain;
	private final Bag bag;
	private final Controls controls;
	private final Hands hands;
	private final LocalPlayer player;

	private PathSearch.Goal goal;
	private boolean dig;
	private Predicate<ItemStack> scaffold;
	/** What it was told to climb with. Of that it only uses what the build has no need for, as long as there is any. */
	private Predicate<ItemStack> allowed;
	/** There was no way with that, so now it may use everything. */
	private boolean all;
	/** How many of those may be used, when the build needs the rest of them. */
	java.util.function.IntSupplier limit;
	private PathSearch search;
	private List<PathSearch.Node> path;
	private int index;
	private int stuck;
	private int looking;
	/** The last step it dug for, and how long it has waited for what lies on top of it. */
	private BlockPos opened;
	private int waited;
	private int replans;
	private int hoists;
	private boolean hoisted;
	private int budget;
	private boolean leaned;
	private int doorWait;
	/** Digs its way with this, several blocks at once and some steps ahead. By hand one after the other when it is null. */
	FarDig far;
	private static final int AHEAD = 6;
	private static final int FAR_LIMIT = 60;
	private static final int FAR_SLOW = 240;
	/** The one in its way that is being dug like that, since when, and the one that did not work with. */
	private BlockPos awaited;
	private int awaiting;
	private BlockPos byHand;
	private boolean opening;
	/** Something else needs the hand in this tick. */
	private boolean handy;
	/** Walks up a whole block without jumping. */
	boolean strides;
	/** Something to fly with, or null. What gets away from a monster stays on the ground. */
	Wings wings;
	/** It was in the air a moment ago, and where in the route it is to come down. */
	private int landing;
	/** No way through the air was any good. */
	private boolean grounded;
	/** This whole way is for walking. */
	private boolean afoot;
	private int crashes;
	private static final int MAX_CRASHES = 2;
	/** So long it looks for a way through the air. After that it looks for one on foot, the same as without an elytra. */
	private static final int FLIGHT_LOOK = 12000;
	/** Puts doors back the way they were once the player is through. */
	boolean shutsDoors;
	private BlockPos behind;
	private boolean wasOpen;
	private boolean entered;
	private int closing;

	Walker(Terrain terrain, Bag bag, Controls controls, Hands hands) {
		this.terrain = terrain;
		this.bag = bag;
		this.controls = controls;
		this.hands = hands;
		this.player = terrain.player;
	}

	boolean active() {
		return goal != null;
	}

	/** Without this block the rest of the route would not hold any more. */
	boolean needs(BlockPos pos) {
		if (path == null) {
			return true;
		}
		for (int i = Math.max(0, index - 1); i < path.size(); i++) {
			BlockPos at = path.get(i).pos;
			if (pos.getY() < at.getY() && Math.abs(at.getX() - pos.getX()) <= 1 && Math.abs(at.getZ() - pos.getZ()) <= 1) {
				return true;
			}
		}
		return false;
	}

	/** The rest of the way leads through here, so nothing may be put there yet. */
	boolean crosses(BlockPos pos) {
		if (path == null) {
			return pos.getY() >= terrain.feet().getY();
		}
		for (int i = Math.max(0, index - 1); i < path.size(); i++) {
			BlockPos at = path.get(i).pos;
			BlockPos last = i == 0 ? at : path.get(i - 1).pos;
			BlockPos next = i + 1 < path.size() ? path.get(i + 1).pos : at;
			if (pos.getX() == at.getX() && pos.getZ() == at.getZ()) {
				if (pos.getY() >= at.getY() && pos.getY() <= Math.max(Math.max(at.getY(), last.getY()) + 1, next.getY() > at.getY() ? next.getY() + 1 : 0)) {
					return true;
				}
			} else if (path.get(i).move == PathSearch.Move.DIAGONAL && pos.getY() >= at.getY() && pos.getY() <= at.getY() + 1
					&& (pos.getX() == at.getX() && pos.getZ() == last.getZ() || pos.getX() == last.getX() && pos.getZ() == at.getZ())) {
				return true;
			}
		}
		return false;
	}

	/** Where the way ends, once there is one. */
	BlockPos end() {
		return path == null ? null : path.getLast().pos;
	}

	/** It need not stand exactly in the middle at the end. Nothing has to be aimed at from there. */
	boolean loose;

	/** scaffold: which items may be placed to climb, or null for no climbing by placing blocks. */
	void start(PathSearch.Goal newGoal, boolean mayDig, Predicate<ItemStack> scaffoldItems) {
		start(newGoal, mayDig, scaffoldItems, 0);
	}

	/** nodes: how long to look for a way at the most, for what is close by or not worth more. 0 is the usual. */
	void start(PathSearch.Goal newGoal, boolean mayDig, Predicate<ItemStack> scaffoldItems, int nodes) {
		start(newGoal, mayDig, scaffoldItems, nodes, false);
	}

	/**
	 * Digs its way there without taking off, for whoever works along the way. In the air nothing can be dug, and with the next
	 * flight it would leave behind what it has just begun, for good.
	 */
	void stride(PathSearch.Goal newGoal, int nodes) {
		start(newGoal, true, null, nodes, true);
	}

	private void start(PathSearch.Goal newGoal, boolean mayDig, Predicate<ItemStack> scaffoldItems, int nodes, boolean walks) {
		afoot = walks;
		budget = nodes;
		loose = false;
		goal = newGoal;
		dig = mayDig;
		allowed = scaffoldItems;
		all = false;
		replans = 0;
		hoists = 0;
		grounded = afoot;
		crashes = 0;
		plan();
	}

	/** Jumps and puts one thing underneath, whatever a route would say about this place. */
	void raise(Predicate<ItemStack> item) {
		BlockPos feet = terrain.feet();
		start(PathSearch.at(feet.above()), false, item);
		PathSearch.Node up = new PathSearch.Node(feet.above());
		up.move = PathSearch.Move.PILLAR;
		path = java.util.List.of(new PathSearch.Node(feet), up);
		index = 1;
		search = null;
		all = true;
		scaffold = item;
	}

	/** How far ahead to look for a way at a time: as far as the land is known with wings, and otherwise as far as usual. */
	double stretch(BlockPos target, double usual) {
		if (wings == null || !wings.ready()) {
			return usual;
		}
		Vec3 way = Vec3.atCenterOf(target).subtract(player.position());
		double away = way.length();
		for (double far = Math.min(away, LONG_FLIGHT); far > usual; far -= 12) {
			if (terrain.loaded(BlockPos.containing(player.position().add(way.scale(far / away))))) {
				return far;
			}
		}
		return usual;
	}

	private static final double LONG_FLIGHT = 128;

	/** Something else moved the player, so the route starts over from here. */
	void again() {
		if (goal != null) {
			replans = 0;
			grounded = afoot;
			plan();
		}
	}

	void cancel() {
		goal = null;
		path = null;
		search = null;
		landing = 0;
	}

	private void plan() {
		path = null;
		stuck = 0;
		looking = 0;
		landing = 0;
		leaned = false;
		int extra = allowed == null || all ? 0 : bag.extra(allowed);
		// Up on the build that would only cost time: there is no way up without blocks. On an errand there often is.
		boolean sparing = extra > 0 || allowed != null && !all && limit == null;
		scaffold = sparing ? s -> allowed.test(s) && bag.extra(s.getItem()) > 0 : allowed;
		search = new PathSearch(terrain, bag, terrain.feet(), goal, dig, sparing ? within(extra) : most(), wings != null && !grounded && wings.ready(), false);
		search.limit = search.flies ? budget > 0 ? Math.min(budget, FLIGHT_LOOK) : FLIGHT_LOOK : extra == 0 && sparing && most() > 0 && budget == 0 ? SPARING_LOOK : budget;
	}

	private int within(int blocks) {
		return limit == null ? blocks : Math.min(blocks, limit.getAsInt());
	}

	/** How many climbing blocks there are at the very most, with those that the build needs. */
	private int most() {
		return allowed == null ? 0 : within(bag.count(allowed));
	}

	private Hands.Result replan() {
		Pilot.debug("replan " + replans + " at " + player.position() + (path != null && index < path.size() ? " step " + path.get(index).move + " to " + path.get(index).pos + " after " + stuck + " ticks, there " + Terrain.id(terrain.state(path.get(index).pos)) + " on " + Terrain.id(terrain.state(path.get(index).pos.below()))
				+ ", overhead " + Terrain.id(terrain.state(terrain.feet().above(2))) + ", under the feet " + Terrain.id(terrain.state(terrain.feet().below())) + (player.isInWater() ? ", in water" : "") + (player.onGround() ? "" : ", in the air") : ""));
		if (++replans > MAX_REPLANS) {
			cancel();
			return Hands.Result.FAILED;
		}
		plan();
		return Hands.Result.BUSY;
	}

	Hands.Result tick() {
		return tick(List.of(), false);
	}

	/** besides: what the job wants dug from here at the same time. stay: it does not go on before that is done. */
	Hands.Result tick(List<BlockPos> besides, boolean stay) {
		handy = false;
		opening = false;
		Hands.Result result = stay ? Hands.Result.BUSY : step();
		if (far != null && !handy) {
			List<BlockPos> wishes = new ArrayList<>(besides);
			wishes.removeIf(this::carries);
			if (opening && !wishes.contains(awaited)) {
				wishes.add(awaited);
			}
			for (BlockPos pos : ahead()) {
				if (!wishes.contains(pos)) {
					wishes.add(pos);
				}
			}
			if (!wishes.isEmpty()) {
				far.sweep(wishes);
			}
		}
		return result;
	}

	/** What has to go for the next few steps, as far as that can be done from here. */
	private List<BlockPos> ahead() {
		List<BlockPos> next = new ArrayList<>();
		if (path == null || !dig) {
			return next;
		}
		for (int i = Math.max(1, index); i < path.size() && i < index + AHEAD; i++) {
			PathSearch.Node node = path.get(i);
			List<BlockPos> body = terrain.door(node.pos) ? List.of() : body(path.get(i - 1).pos, node);
			if (body.isEmpty()) {
				return next;
			}
			for (BlockPos pos : body) {
				if (!solid(pos, node.pos) || far.asked(pos)) {
					continue;
				}
				if (!sweeps(pos) || carries(pos)) {
					return next;
				}
				next.add(pos);
			}
		}
		return next;
	}

	/** All that has to be open for a step, the first to go first. Empty for steps that need the player to be there. */
	private static List<BlockPos> body(BlockPos from, PathSearch.Node node) {
		BlockPos to = node.pos;
		return switch (node.move) {
			case WALK, DIAGONAL -> List.of(to.above(), to);
			case CLIMB -> List.of(from.above(2), to.above(), to);
			case DROP -> {
				List<BlockPos> body = new ArrayList<>();
				for (int y = from.getY() + 1; y >= to.getY(); y--) {
					body.add(new BlockPos(to.getX(), y, to.getZ()));
				}
				yield body;
			}
			default -> List.of();
		};
	}

	/** Under gravel it waits until it stands before it, and sees what comes down. */
	private boolean sweeps(BlockPos pos) {
		return !pos.equals(byHand) && !(terrain.state(pos).getBlock() instanceof FallingBlock) && !(terrain.state(pos.above()).getBlock() instanceof FallingBlock)
				&& far.sweeps(pos);
	}

	/** The rest of the way goes over this. */
	boolean carries(BlockPos pos) {
		for (int i = Math.max(0, index - 1); path != null && i < path.size(); i++) {
			if (path.get(i).pos.below().equals(pos)) {
				return true;
			}
		}
		return false;
	}

	/** Whether the one in its way gets dug along with the others. When that takes too long it does it by hand. */
	private boolean opens(BlockPos blocked) {
		if (far == null || blocked.equals(byHand) || !player.onGround() || !far.asked(blocked) && !sweeps(blocked)) {
			return false;
		}
		if (!blocked.equals(awaited)) {
			awaited = blocked.immutable();
			awaiting = 0;
		}
		if (++awaiting > (far.underWay() ? FAR_SLOW : FAR_LIMIT)) {
			Pilot.debug("digs out " + blocked.toShortString() + " by hand, a " + Terrain.id(terrain.state(blocked)));
			byHand = awaited;
			return false;
		}
		opening = true;
		return true;
	}

	private Hands.Result step() {
		if (goal == null) {
			return Hands.Result.DONE;
		}
		if (landing > 0 && path != null) {
			boolean there = wings.landed(path.get(landing).pos);
			index = landing;
			landing = 0;
			stuck = 0;
			if (!there) {
				grounded = ++crashes >= MAX_CRASHES;
				return replan();
			}
		}
		if (path == null) {
			if (!player.onGround() && !player.isInWater()) {
				return Hands.Result.BUSY;
			}
			if (hoist()) {
				hoisted = true;
				return Hands.Result.BUSY;
			}
			if (hoisted) {
				// Starts over from where it stands now.
				hoisted = false;
				plan();
			}
			if (search.expanded() == 0 && !search.start().equals(terrain.feet())) {
				// Asked for in the middle of a jump. From up there every step would be one too high.
				plan();
			}
			PathSearch.State state;
			long end = System.nanoTime() + SEARCH_NANOS;
			do {
				state = search.step(NODES_AT_ONCE);
			} while (state == PathSearch.State.RUNNING && System.nanoTime() < end);
			switch (state) {
				case RUNNING -> {
					if (++looking % LONG_LOOK == 0) {
						Pilot.debug("still looking for a way after " + looking + " ticks and " + search.expanded() + " nodes");
					}
					return Hands.Result.BUSY;
				}
				case FAILED -> {
					if (search.flies) {
						Pilot.debug("no way through the air from " + terrain.feet() + " after " + search.expanded() + " nodes");
						grounded = true;
						plan();
						return Hands.Result.BUSY;
					}
					Pilot.debug("no route from " + terrain.feet() + " after " + search.expanded() + " nodes" + (search.expanded() > 3 ? "" : ", " + most() + " blocks to climb with, " + terrain.around(terrain.feet())));
					if (!all && scaffold != allowed && most() > within(bag.extra(allowed))) {
						all = true;
						plan();
						return Hands.Result.BUSY;
					}
					cancel();
					return Hands.Result.FAILED;
				}
				case FOUND -> {
					path = search.path();
					Pilot.debug("route of " + path.size() + " after " + search.expanded() + " nodes");
					search = null;
					index = 1;
				}
			}
		}
		if (index >= path.size()) {
			if (!loose && !center(path.getLast().pos, 0.2)) {
				return ++stuck > STUCK_TICKS ? replan() : Hands.Result.BUSY;
			}
			cancel();
			return Hands.Result.DONE;
		}
		return follow(path.get(index - 1).pos, path.get(index));
	}

	/**
	 * On the lower half of a stair, which no route knows as a place to be. The search would start in the air beside it, and
	 * nothing it says could be done from here. Walking into the stair gets the player on top of it.
	 */
	private boolean hoist() {
		double up = player.getY() - Math.floor(player.getY());
		if (up < 0.3 || up > 0.7 || hoists >= HOIST_LIMIT || terrain.standable(terrain.feet())) {
			return false;
		}
		for (double dx = -0.3; dx <= 0.3; dx += 0.3) {
			for (double dz = -0.3; dz <= 0.3; dz += 0.3) {
				BlockPos stair = BlockPos.containing(player.getX() + dx, player.getY(), player.getZ() + dz);
				if (terrain.floor(stair) && terrain.passable(stair.above()) && terrain.headroom(stair.above(2))) {
					hoists++;
					center(stair, 0.05);
					return true;
				}
			}
		}
		return false;
	}

	private Hands.Result follow(BlockPos from, PathSearch.Node node) {
		while (strides && index + 1 < path.size() && level(node, player.getY()) && level(path.get(index + 1), player.getY()) && player.onGround()
				&& flat(node.pos) < CUT * CUT && roomy(node.pos) && roomy(path.get(index + 1).pos)) {
			// Towards the one after that already. Turning at the middle of every block takes most of the speed.
			from = node.pos;
			node = path.get(++index);
			stuck = 0;
		}
		BlockPos to = node.pos;
		if (++stuck > STUCK_TICKS) {
			return replan();
		}
		if (node.move == PathSearch.Move.FLY) {
			return takeOff(from);
		}
		if (terrain.water(to)) {
			controls.depth = to.getY() + 0.1;
		}
		if (node.move == PathSearch.Move.WALK) {
			Direction.Axis way = to.getX() != from.getX() ? Direction.Axis.X : Direction.Axis.Z;
			boolean through = !touches(from);
			for (BlockPos pos : new BlockPos[] {from, from.above(), to, to.above()}) {
				// A door it is out of already has been shut behind it.
				if (terrain.shut(pos, way) && !(through && pos.getX() == from.getX() && pos.getZ() == from.getZ())) {
					handy = true;
					return open(pos);
				}
			}
			doorWait = 0;
		}
		BlockPos blocked = firstBlocked(from, node);
		if (blocked != null) {
			if (!dig) {
				return replan();
			}
			if (spared.test(blocked)) {
				return Hands.Result.BUSY;
			}
			if (node.move == PathSearch.Move.DIG_DOWN && !center(from, 0.2)) {
				return Hands.Result.BUSY;
			}
			// Hold on to the ladder meanwhile.
			controls.sneak = player.onClimbable() && !player.onGround();
			if (!opens(blocked)) {
				handy = true;
				if (hands.dig(blocked) == Hands.Result.FAILED) {
					return replan();
				}
			}
			opened = to;
			waited = 0;
			stuck = 0;
			return Hands.Result.BUSY;
		}
		if (node.move == PathSearch.Move.PILLAR) {
			handy = true;
			return pillar(from, to);
		}
		boolean laying = node.move == PathSearch.Move.BRIDGE || node.move == PathSearch.Move.STEP_DOWN;
		if (laying && !terrain.floor(to.below())) {
			handy = true;
			return lay(from, to);
		}
		if (arrived(to)) {
			index++;
			stuck = 0;
			leaned = false;
				PathSearch.Node next = index < path.size() ? path.get(index) : null;
			if (next != null && (next.move == PathSearch.Move.WALK || next.move == PathSearch.Move.DIAGONAL || next.move == PathSearch.Move.CLIMB)) {
				// Straight on. Letting go of the keys for a tick at every block costs a fifth of the speed.
				return follow(to, next);
			}
			return Hands.Result.BUSY;
		}
		if (player.getY() < to.getY() - 2.5 || player.getY() > Math.max(from.getY() + 2, to.getY() + 5)) {
			return replan();
		}
		if (comingDown(from, to)) {
			return Hands.Result.BUSY;
		}
		boolean floorGone = node.move != PathSearch.Move.DROP && !terrain.carries(to.below()) && !terrain.water(to) && !terrain.step(to) && !terrain.ladder(to);
		if (floorGone) {
			return replan();
		}
		if (node.move != PathSearch.Move.LADDER) {
			steer(to);
			if (player.isInWater()) {
				controls.wade = Vec3.atBottomCenterOf(to);
			}
			controls.pace = pace();
		} else {
			center(to, 0.15);
		}
		if (player.onClimbable()) {
			controls.jump = player.getY() < to.getY();
		} else if (player.isInWater()) {
			controls.jump = player.getY() < to.getY() + 0.3;
		} else if (node.move == PathSearch.Move.CLIMB) {
			controls.step = strides && stuck <= HELD_UP;
			controls.jump = !controls.step && player.getY() < to.getY() - 0.3;
		} else if (stuck > HELD_UP && player.onGround() && player.horizontalCollision) {
			// Such as inside a cauldron, which has a rim to get over.
			controls.jump = true;
		}
		return Hands.Result.BUSY;
	}

	/** The way goes on through the air. From here on that is up to the wings, and nothing in here gets a turn before they are down again. */
	private Hands.Result takeOff(BlockPos from) {
		handy = true;
		if (!player.onGround() || !center(from, 0.2)) {
			return Hands.Result.BUSY;
		}
		int last = index;
		while (path.get(last).move == PathSearch.Move.FLY) {
			last++;
		}
		if (!wings.hop(path.subList(index, last + 1).stream().map(n -> n.pos).toList())) {
			grounded = ++crashes >= MAX_CRASHES;
			return replan();
		}
		landing = last;
		return Hands.Result.BUSY;
	}

	/** Gravel or sand over the step it has just dug for. Whoever goes in there now gets it on the head. */
	private boolean comingDown(BlockPos from, BlockPos to) {
		if (!Buried.on || !to.equals(opened) || player.blockPosition().getX() == to.getX() && player.blockPosition().getZ() == to.getZ()) {
			return false;
		}
		if (!terrain.level.getEntitiesOfClass(FallingBlockEntity.class, new AABB(to).expandTowards(0, 12, 0)).isEmpty()) {
			return true;
		}
		// On the way down it has opened one more block over that step.
		if (!(terrain.state(to.atY(Math.max(from.getY(), to.getY()) + 2)).getBlock() instanceof FallingBlock)) {
			return false;
		}
		return ++waited <= LOOSE_WAIT + bag.answer();
	}

	private static final double CUT = 1.3;

	private static boolean level(PathSearch.Node node, double y) {
		return (node.move == PathSearch.Move.WALK || node.move == PathSearch.Move.DIAGONAL) && Math.abs(node.pos.getY() - y) < 0.3;
	}

	private double flat(BlockPos pos) {
		double dx = pos.getX() + 0.5 - player.getX();
		double dz = pos.getZ() + 0.5 - player.getZ();
		return dx * dx + dz * dz;
	}

	/** Level ground on all sides with nothing in the way, so it does no harm to cut a corner or to go a little too far. */
	private boolean roomy(BlockPos pos) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				BlockPos at = pos.offset(dx, 0, dz);
				if (!terrain.passable(at) || !terrain.headroom(at.above()) || !terrain.floor(at.below())) {
					return false;
				}
			}
		}
		return true;
	}

	/** Slowly where it has to be exact, and faster the longer it goes on like this. */
	private double pace() {
		int plain = 0;
		int straight = 0;
		int free = 0;
		for (int i = index; i < path.size() && i < index + LONG_STRETCH; i++) {
			PathSearch.Node node = path.get(i);
			if (node.move != PathSearch.Move.WALK && node.move != PathSearch.Move.DIAGONAL || node.pos.getY() != path.get(index).pos.getY()) {
				break;
			}
			plain++;
			if (free == i - index && roomy(node.pos)) {
				free++;
			}
			if (straight == i - index && node.pos.subtract(path.get(i - 1).pos).equals(path.get(index).pos.subtract(path.get(index - 1).pos))) {
				straight++;
			}
		}
		return straight >= LONG_STRETCH || free >= 4 ? Tricks.DASH : straight >= 4 || free >= 2 ? Tricks.RUN : plain >= 2 ? Tricks.BRISK : Tricks.WALK;
	}

	/** Right-clicks a door and waits for it to move. */
	private Hands.Result open(BlockPos door) {
		if (doorWait > 0) {
			doorWait--;
			return Hands.Result.BUSY;
		}
		Placer.Click click = hands.placer.findUse(player.position(), door, new Rules.Use(s -> true, null, false, false), false);
		if (click == null) {
			return replan();
		}
		boolean open = terrain.state(door).getValue(BlockStateProperties.OPEN);
		if (hands.press(click, s -> true, 0, hit -> true) == Hands.Result.DONE) {
			doorWait = DOOR_WAIT;
			if (shutsDoors && behind == null) {
				behind = door.immutable();
				wasOpen = open;
				entered = false;
				closing = 0;
			}
		}
		return Hands.Result.BUSY;
	}

	/** Some part of the player is still over this block, whatever its height. */
	private boolean touches(BlockPos pos) {
		return player.getBoundingBox().intersects(pos.getX(), player.getY(), pos.getZ(), pos.getX() + 1, player.getY() + 1, pos.getZ() + 1);
	}

	/** Puts the last door back the way it was. Returns true while it is busy with that. */
	boolean closeBehind() {
		if (behind == null) {
			return false;
		}
		BlockState state = terrain.state(behind);
		boolean inside = touches(behind);
		entered |= inside;
		if (!entered || inside) {
			return false;
		}
		if (doorWait > 0) {
			doorWait--;
			return true;
		}
		if (!terrain.door(behind) || state.getValue(BlockStateProperties.OPEN) == wasOpen || ++closing > CLOSE_LIMIT) {
			behind = null;
			return false;
		}
		Placer.Click click = hands.placer.findUse(player.position(), behind, new Rules.Use(s -> true, null, false, false), false);
		if (click == null) {
			return false;
		}
		if (hands.press(click, s -> true, 0, hit -> true) == Hands.Result.DONE) {
			doorWait = DOOR_WAIT;
		}
		return true;
	}

	/**
	 * The step it is on needs a tool or a climbing block in hand. While it only leans out to lay a floor the hand is still
	 * free, and what the build wants there may as well be placed.
	 */
	boolean handsBusy() {
		if (path == null || index < 1 || index >= path.size()) {
			return false;
		}
		PathSearch.Node node = path.get(index);
		return node.move == PathSearch.Move.PILLAR || leaned && !terrain.floor(node.pos.below()) || firstBlocked(path.get(index - 1).pos, node) != null;
	}

	/** What somebody else digs out of its way, so its own hands stay off it. */
	Predicate<BlockPos> spared = pos -> false;

	/** Knows its way and is not still looking for one. */
	boolean planned() {
		return path != null;
	}

	/** What it would dig out next to go on, or null. */
	BlockPos inTheWay() {
		return path == null || index < 1 || index >= path.size() ? null : firstBlocked(path.get(index - 1).pos, path.get(index));
	}

	/** The next block of this step that still has to be dug out. */
	private BlockPos firstBlocked(BlockPos from, PathSearch.Node node) {
		BlockPos to = node.pos;
		switch (node.move) {
			case WALK, DIAGONAL, BRIDGE, STEP_DOWN -> {
				return first(to, to.above(), to);
			}
			case CLIMB -> {
				return player.getY() > to.getY() - 0.3 ? first(to, to.above(), to) : first(to, from.above(2), to.above(), to);
			}
			case DROP -> {
				for (int y = from.getY() + 1; y >= to.getY(); y--) {
					BlockPos pos = new BlockPos(to.getX(), y, to.getZ());
					if (solid(pos, to)) {
						return pos;
					}
				}
				return null;
			}
			case DIG_DOWN -> {
				return first(to, to);
			}
			case LADDER -> {
				return terrain.water(from) ? first(to, to, to.above()) : null;
			}
			case PILLAR -> {
				return first(to, from.above(2));
			}
			default -> {
				return null;
			}
		}
	}

	private BlockPos first(BlockPos to, BlockPos... positions) {
		for (BlockPos pos : positions) {
			if (solid(pos, to)) {
				return pos;
			}
		}
		return null;
	}

	/** Something half high is no obstacle where the feet go, but it is at head height. */
	private boolean solid(BlockPos pos, BlockPos to) {
		return !(pos.equals(to) ? terrain.passable(pos) : terrain.headroom(pos)) && !terrain.water(pos) && !(pos.equals(to) && terrain.step(pos)) && !terrain.door(pos);
	}

	/** Leans over the edge and places a block to walk on. */
	private Hands.Result lay(BlockPos from, BlockPos to) {
		BlockPos cell = to.below();
		if (bag.count(scaffold) == 0) {
			controls.sneak = true;
			return bag.settled() ? replan() : Hands.Result.BUSY;
		}
		Direction side = Direction.getApproximateNearest(to.getX() - from.getX(), 0, to.getZ() - from.getZ());
		controls.sneak = true;
		if (!leaned) {
			leaned = lean(from, side);
			return Hands.Result.BUSY;
		}
		Placer.Job job = new Placer.Job(cell, null, scaffold, net.minecraft.world.item.Items.STONE, false);
		Placer.Click click = hands.placer.find(player.position(), job, false);
		if (click == null) {
			return replan();
		}
		if (hands.press(click, scaffold, 0, hit -> true) == Hands.Result.DONE) {
			terrain.placed.add(cell.immutable());
		}
		return Hands.Result.BUSY;
	}

	/** Sneaks to the edge of a block. Returns true once there. */
	boolean lean(BlockPos pos, Direction side) {
		controls.sneak = true;
		double x = pos.getX() + 0.5;
		double z = pos.getZ() + 0.5;
		double along = (player.getX() - x) * side.getStepX() + (player.getZ() - z) * side.getStepZ();
		if (along >= LEAN - 0.05) {
			return true;
		}
		steer(x + side.getStepX() * 1.3, z + side.getStepZ() * 1.3);
		return false;
	}

	/** Jump and place a block underneath. */
	private Hands.Result pillar(BlockPos from, BlockPos to) {
		if (player.onGround() && !player.isInWater() && player.getY() < from.getY() - 0.6) {
			// The server has taken back the block that it stood on.
			return replan();
		}
		if (terrain.floor(from) && player.onGround() && player.getY() > to.getY() - 0.2) {
			terrain.placed.add(from.immutable());
			index++;
			stuck = 0;
			return Hands.Result.BUSY;
		}
		if (terrain.deepSnow(from)) {
			return hands.dig(from) == Hands.Result.FAILED ? replan() : Hands.Result.BUSY;
		}
		if (bag.count(scaffold) == 0) {
			return bag.settled() ? replan() : Hands.Result.BUSY;
		}
		if (terrain.afloat(from)) {
			// Nothing to climb from yet, so a block goes into the water below, against whatever is beside it.
			Placer.Click click = hands.placer.find(player.position(), new Placer.Job(from.below(), null, scaffold, net.minecraft.world.item.Items.STONE, false), false);
			if (click == null) {
				return center(from, 0.2) ? replan() : Hands.Result.BUSY;
			}
			if (hands.press(click, scaffold, 0, hit -> true) == Hands.Result.DONE) {
				terrain.placed.add(from.below().immutable());
			}
			return Hands.Result.BUSY;
		}
		if (player.onGround() && !center(from, 0.2)) {
			return Hands.Result.BUSY;
		}
		boolean ready = bag.equip(scaffold);
		Controls.turn(player, player.getYRot(), 90f);
		if (!ready) {
			return Hands.Result.BUSY;
		}
		controls.jump = true;
		controls.sneak = Placer.reacts(terrain.state(from.below()));
		if (player.getY() >= to.getY() + 0.02 && !terrain.floor(from)) {
			// Grass or snow hides the ground, but a click on it puts the block in its place.
			boolean hidden = !terrain.state(from).isAir() && !terrain.state(from).getShape(terrain.level, from).isEmpty();
			hands.useOn(hidden ? from : from.below(), hidden ? null : Direction.UP, scaffold);
			if (controls.use) {
				// Noted right away, or a stop before landing would leave it behind.
				terrain.placed.add(from.immutable());
			}
		}
		return Hands.Result.BUSY;
	}

	private boolean arrived(BlockPos to) {
		double dx = to.getX() + 0.5 - player.getX();
		double dz = to.getZ() + 0.5 - player.getZ();
		boolean settled = player.onGround() || player.isInWater() || player.onClimbable();
		return dx * dx + dz * dz < 0.35 * 0.35 && Math.abs(player.getY() - to.getY()) < 0.6 && settled;
	}

	/** Moves to the middle of a block. Returns true once there. */
	boolean center(BlockPos pos, double tolerance) {
		double dx = pos.getX() + 0.5 - player.getX();
		double dz = pos.getZ() + 0.5 - player.getZ();
		if (dx * dx + dz * dz <= tolerance * tolerance) {
			return true;
		}
		steer(pos);
		return false;
	}

	private void steer(BlockPos to) {
		steer(to.getX() + 0.5, to.getZ() + 0.5);
	}

	private void steer(double x, double z) {
		Vec3 eye = player.getEyePosition();
		double dx = x - eye.x;
		double dz = z - eye.z;
		float yaw = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f;
		controls.forward = Controls.turn(player, yaw, 20f);
	}
}
