package taskpilot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Plans a route to a goal and walks it, digging or climbing where the route says so. */
final class Walker {
	private static final int NODES_PER_TICK = 3000;
	private static final int STUCK_TICKS = 60;
	private static final int MAX_REPLANS = 4;
	private static final int DOOR_WAIT = 12;
	private static final int DOOR_LIMIT = 200;
	/** So long after the last block it can take until gravel above it begins to fall, without lag. */
	private static final int LOOSE_WAIT = 15;
	/** Steps to tell the digger about. More are out of reach anyway. */
	private static final int AHEAD = 5;
	/** Then it tries a jump instead of walking up. */
	private static final int HELD_UP = 10;
	private static final int LONG_STRETCH = 7;
	static final int HIGHEST = 64;
	private static final double FALLING = -0.5;

	private static final double OFF_ROUTE = 1.3;

	private final Terrain terrain;
	private final Bag bag;
	private final Controls controls;
	private final Hands hands;
	private final LocalPlayer player;
	/** Starts on the blocks of the next step while still walking, like a player holding both keys. */
	boolean digAhead;
	/** Getting away from something, or after it. */
	boolean haste;
	/** Something still has to be done from down here before it stacks blocks up. */
	BooleanSupplier hold = () -> false;
	/** Something to fly with, or null. */
	Wings wings;
	/** This way may lead through the air. */
	private boolean flying;
	/** It was in the air a moment ago, and where in the route it is to come down. */
	private int landing;
	private int crashes;
	private static final int MAX_CRASHES = 2;
	/** So long it looks for a way through the air. After that it looks for one on foot, the same as without an elytra. */
	private static final int FLIGHT_LOOK = 15000;
	private static final double LONG_FLIGHT = 128;
	/** The most blocks it may stack up on one route. */
	int highest = HIGHEST;

	private PathSearch.Goal goal;
	private boolean dig;
	private Predicate<ItemStack> scaffold;
	private PathSearch search;
	private List<PathSearch.Node> path;
	private int index;
	private int stuck;
	private int replans;
	/** The door it opened, to be shut again once the player has gone through. */
	private BlockPos behind;
	private boolean wentThrough;
	private int behindTicks;
	private int doorTicks;
	private BlockPos linedUp;
	/** The last step it had to dig for, and for how long it has been waiting for what lies above that. */
	private BlockPos opened;
	private int waited;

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

	/** On its way to exactly this. */
	boolean heads(PathSearch.Goal to) {
		return goal != null && goal == to;
	}

	/** The rest of the route stands on this block. */
	boolean needs(BlockPos pos) {
		for (int i = Math.max(0, index - 1); path != null && i < path.size(); i++) {
			if (path.get(i).pos.below().equals(pos)) {
				return true;
			}
		}
		return false;
	}

	/** The next step is one up on a block put below the feet. */
	boolean stacks() {
		return path != null && index < path.size() && path.get(index).move == PathSearch.Move.PILLAR;
	}

	/** In the middle of that. The block only counts as put there by this mod in the tick after landing on it. */
	boolean stacking() {
		return stacks() && (!player.onGround() || terrain.floor(path.get(index - 1).pos));
	}

	/** scaffold: which items may be placed to climb, or null for no climbing by placing blocks. */
	void start(PathSearch.Goal newGoal, boolean mayDig, Predicate<ItemStack> scaffoldItems) {
		start(newGoal, mayDig, scaffoldItems, false);
	}

	/** The same for a longer way, through the air if it has something to fly with and that is quicker. */
	void fly(PathSearch.Goal newGoal, boolean mayDig, Predicate<ItemStack> scaffoldItems) {
		start(newGoal, mayDig, scaffoldItems, true);
	}

	private void start(PathSearch.Goal newGoal, boolean mayDig, Predicate<ItemStack> scaffoldItems, boolean mayFly) {
		goal = newGoal;
		dig = mayDig;
		scaffold = scaffoldItems;
		flying = mayFly;
		replans = 0;
		crashes = 0;
		plan();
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

	/** The same, with a route that was already searched. It is only used when it starts where the player is. */
	void start(PathSearch.Goal newGoal, boolean mayDig, Predicate<ItemStack> scaffoldItems, List<PathSearch.Node> route) {
		start(newGoal, mayDig, scaffoldItems);
		if (route != null && route.getFirst().pos.equals(terrain.feet())) {
			path = route;
			search = null;
			index = 1;
		}
	}

	/** Steps still to go, or a lot while it doesn't know the way yet. */
	int left() {
		return path == null ? Integer.MAX_VALUE : path.size() - index;
	}

	void cancel() {
		goal = null;
		path = null;
		search = null;
		landing = 0;
	}

	/** Something else has moved the player, so the route no longer begins here. That doesn't count as a failure. */
	void planAnew() {
		if (goal != null) {
			path = null;
			search = null;
		}
	}

	private void plan() {
		path = null;
		linedUp = null;
		stuck = 0;
		landing = 0;
		int blocks = scaffold == null ? 0 : Math.min(highest, bag.count(scaffold));
		search = new PathSearch(terrain, bag, terrain.feet(), goal, dig, blocks, flying && wings != null && wings.ready(), false);
		search.limit = search.flies ? FLIGHT_LOOK : 0;
	}

	private Hands.Result replan() {
		Pilot.debug("replan " + replans + " at " + player.position() + (path != null && index < path.size() ? " step " + path.get(index).move + " to " + path.get(index).pos + ", in " + Terrain.id(terrain.state(terrain.feet())) + " on " + Terrain.id(terrain.state(terrain.feet().below())) : ""));
		if (++replans > MAX_REPLANS) {
			cancel();
			return Hands.Result.FAILED;
		}
		plan();
		return Hands.Result.BUSY;
	}

	Hands.Result tick() {
		if (goal == null) {
			return Hands.Result.DONE;
		}
		if (behind != null && shutBehind()) {
			return Hands.Result.BUSY;
		}
		if (landing > 0 && path != null) {
			boolean there = wings.landed(path.get(landing).pos);
			index = landing;
			landing = 0;
			stuck = 0;
			if (!there) {
				flying = ++crashes < MAX_CRASHES;
				return replan();
			}
		}
		if (path == null) {
			if (!player.onGround() && !player.isInWater()) {
				return Hands.Result.BUSY;
			}
			if (search == null) {
				plan();
			}
			switch (search.step(NODES_PER_TICK)) {
				case RUNNING -> {
					return Hands.Result.BUSY;
				}
				case FAILED -> {
					if (search.flies) {
						Pilot.debug("no way through the air from " + terrain.feet() + " after " + search.expanded() + " nodes");
						flying = false;
						plan();
						return Hands.Result.BUSY;
					}
					Pilot.debug("no route from " + terrain.feet() + " after " + search.expanded() + " nodes");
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
		// Knocked away, or back from a fight. What lies between here and the route was never looked at, and in the Nether may be lava.
		if (terrain.nether() && offRoute(path.get(Math.min(index, path.size()) - 1).pos, path.get(Math.min(index, path.size() - 1)).pos)) {
			Pilot.debug("off the route at " + player.position());
			plan();
			return Hands.Result.BUSY;
		}
		if (index >= path.size()) {
			if (!center(path.getLast().pos, 0.2)) {
				return ++stuck > STUCK_TICKS ? replan() : Hands.Result.BUSY;
			}
			cancel();
			return Hands.Result.DONE;
		}
		return follow(path.get(index - 1).pos, path.get(index));
	}

	/** Further to the side of this step than walking it ever leads. */
	private boolean offRoute(BlockPos from, BlockPos to) {
		double x = player.getX() - from.getX() - 0.5;
		double z = player.getZ() - from.getZ() - 0.5;
		int dx = to.getX() - from.getX();
		int dz = to.getZ() - from.getZ();
		double along = Math.clamp((x * dx + z * dz) / Math.max(1, dx * dx + dz * dz), 0, 1);
		return Math.hypot(x - along * dx, z - along * dz) > OFF_ROUTE;
	}

	/** The way goes on through the air. From here on that is up to the wings, and nothing in here gets a turn before they are down again. */
	private Hands.Result takeOff(BlockPos from) {
		if (!player.onGround() || !center(from, 0.2)) {
			return Hands.Result.BUSY;
		}
		int last = index;
		while (path.get(last).move == PathSearch.Move.FLY) {
			last++;
		}
		if (!wings.hop(path.subList(index, last + 1).stream().map(n -> n.pos).toList())) {
			flying = ++crashes < MAX_CRASHES;
			return replan();
		}
		landing = last;
		return Hands.Result.BUSY;
	}

	private Hands.Result follow(BlockPos from, PathSearch.Node node) {
		BlockPos to = node.pos;
		if (node.move == PathSearch.Move.FLY) {
			return ++stuck > STUCK_TICKS ? replan() : takeOff(from);
		}
		// Falling to the bottom of a deep pit takes a while.
		boolean falling = node.move == PathSearch.Move.DROP && player.getDeltaMovement().y < FALLING;
		if (!falling && ++stuck > STUCK_TICKS) {
			return replan();
		}
		if (terrain.water(to)) {
			controls.depth = to.getY() + 0.1;
		}
		if (terrain.door(to) && !to.equals(linedUp)) {
			if (!center(from, 0.2)) {
				return Hands.Result.BUSY;
			}
			linedUp = to;
		}
		BlockPos door = terrain.shut(to) ? to : terrain.shut(from) && player.getBoundingBox().intersects(new AABB(from)) ? from : null;
		if (door != null) {
			if (!door.equals(behind)) {
				behind = door.immutable();
				wentThrough = false;
				behindTicks = 0;
				doorTicks = 0;
			}
			return click(door) ? Hands.Result.BUSY : replan();
		}
		BlockPos back = putBack(from, to);
		BlockPos blocked = back != null ? back : firstBlocked(from, node);
		if (dig && terrain.digger != null && terrain.digger.ahead) {
			lookAhead();
		}
		if (blocked != null) {
			if (!dig) {
				return replan();
			}
			if (node.move == PathSearch.Move.DIG_DOWN && !center(from, 0.2)) {
				return Hands.Result.BUSY;
			}
			if (hands.dig(blocked) == Hands.Result.FAILED) {
				return replan();
			}
			opened = to;
			waited = 0;
			stuck = 0;
			return Hands.Result.BUSY;
		}
		if (node.move == PathSearch.Move.PILLAR) {
			return pillar(from, to);
		}
		PathSearch.Node next = terrain.strides ? straightOn(from, to) : null;
		// Down a stair it lands beyond the middle of each step. Going back for that takes longer than the step itself.
		boolean stride = next != null && node.move == PathSearch.Move.DROP && from.getY() - to.getY() == 1 && sameWay(from, to, next.pos);
		if (arrived(to) || stride && player.onGround() && (terrain.feet().equals(to) || terrain.feet().equals(next.pos))) {
			index++;
			stuck = 0;
			// Letting go of the keys for a tick at every block costs a good part of the speed.
			return next != null ? follow(to, next) : Hands.Result.BUSY;
		}
		if (player.getY() < to.getY() - 2.5 || player.getY() > Math.max(from.getY() + 2, to.getY() + 5)) {
			return replan();
		}
		if (comingDown(from, to)) {
			return Hands.Result.BUSY;
		}
		// The block it stood on went meanwhile. From down there it would push against the next one until it counts as stuck.
		if (player.onGround() && !player.isInWater() && to.getY() - player.getY() > (level(node) ? 0.9 : 1.3)) {
			return replan();
		}
		boolean floorGone = node.move != PathSearch.Move.DROP && !terrain.carries(to.below()) && !terrain.water(to);
		if (floorGone) {
			return replan();
		}
		if (to.getX() == from.getX() && to.getZ() == from.getZ()) {
			// Straight up or down through water. Walking on would only lead round in circles.
			center(to, 0.15);
		} else if (!digAhead || terrain.digger != null || !startNextStep(node)) {
			steer(stride && !player.onGround() ? next.pos : to);
			controls.pace = pace();
		}
		if (player.isInWater()) {
			controls.jump = player.getY() < to.getY() + 0.3;
		} else if (node.move == PathSearch.Move.CLIMB) {
			controls.step = terrain.strides && stuck <= HELD_UP;
			controls.jump = !controls.step && player.getY() < to.getY() - 0.3;
		}
		return Hands.Result.BUSY;
	}

	/** The step after this one, if it can go on without stopping. Around a corner beside a drop or lava it slows down first, as it always did. */
	private PathSearch.Node straightOn(BlockPos from, BlockPos at) {
		if (index + 1 >= path.size()) {
			return null;
		}
		PathSearch.Node next = path.get(index + 1);
		boolean walk = level(next) || next.move == PathSearch.Move.CLIMB || next.move == PathSearch.Move.DROP && next.pos.getY() == at.getY() - 1;
		return walk && (sameWay(from, at, next.pos) || !terrain.risky(at)) ? next : null;
	}

	private static boolean level(PathSearch.Node node) {
		return node.move == PathSearch.Move.WALK || node.move == PathSearch.Move.DIAGONAL;
	}

	private static boolean sameWay(BlockPos a, BlockPos b, BlockPos c) {
		return b.getX() - a.getX() == c.getX() - b.getX() && b.getZ() - a.getZ() == c.getZ() - b.getZ();
	}

	/** Slowly where it has to be exact, and faster the longer it goes straight on. */
	private double pace() {
		int plain = 0;
		int straight = 0;
		for (int i = index; i < path.size() && i < index + LONG_STRETCH && level(path.get(i)); i++) {
			if (i < index + 3 && terrain.risky(path.get(i).pos)) {
				return Tricks.WALK;
			}
			plain++;
			if (straight == i - index && (straight == 0 || sameWay(path.get(i - 2).pos, path.get(i - 1).pos, path.get(i).pos))) {
				straight++;
			}
		}
		return straight >= LONG_STRETCH ? Tricks.DASH : straight >= 4 || haste && plain > 0 ? Tricks.RUN : plain >= 2 ? Tricks.BRISK : Tricks.WALK;
	}

	/** Right-clicks a door, again if it hasn't moved after a while. Returns false when neither half is in view. */
	private boolean click(BlockPos door) {
		BlockPos half = terrain.aimAt(door, null) != null ? door : door.above();
		if (terrain.aimAt(half, null) == null) {
			return false;
		}
		hands.use(half, ++doorTicks % DOOR_WAIT == DOOR_WAIT / 2);
		return true;
	}

	/** Shuts the door it came through. Returns true while it is busy with that. */
	private boolean shutBehind() {
		if (!terrain.door(behind) || ++behindTicks > DOOR_LIMIT || player.getEyePosition().distanceTo(Vec3.atCenterOf(behind)) > 4.5) {
			behind = null;
			return false;
		}
		if (player.getBoundingBox().intersects(new AABB(behind))) {
			wentThrough = true;
			return false;
		}
		if (!wentThrough) {
			return false;
		}
		if (terrain.shut(behind) || !click(behind)) {
			behind = null;
			return false;
		}
		return true;
	}

	/** Has the digger work on this step and the next ones. It needs no look at them, so walking goes on meanwhile. */
	private void lookAhead() {
		List<BlockPos> next = new ArrayList<>();
		for (int i = index; i < path.size() && i < index + AHEAD; i++) {
			PathSearch.Node node = path.get(i);
			if (terrain.door(node.pos)) {
				break;
			}
			List<BlockPos> body = body(path.get(i - 1).pos, node);
			boolean fine = !body.isEmpty();
			for (BlockPos pos : body) {
				if (!solid(pos)) {
					continue;
				}
				// Under gravel it waits until it stands before it, and sees what comes down.
				fine = (terrain.digger.reaches(pos) || terrain.digger.busyWith(pos)) && terrain.digger.can(pos) && terrain.mayBreak(pos) && !needs(pos)
						&& !(terrain.state(pos).getBlock() instanceof FallingBlock) && !(terrain.state(pos.above()).getBlock() instanceof FallingBlock);
				if (!fine) {
					break;
				}
				next.add(pos);
			}
			if (!fine) {
				break;
			}
		}
		terrain.digger.want(next);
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

	/** Keeps walking to this step while digging for the next one, when both are in the same direction. */
	private boolean startNextStep(PathSearch.Node node) {
		boolean level = node.move == PathSearch.Move.WALK || node.move == PathSearch.Move.DROP;
		if (!dig || !level || !player.onGround() || index + 1 >= path.size()) {
			return false;
		}
		PathSearch.Node next = path.get(index + 1);
		if (next.move != PathSearch.Move.WALK && next.move != PathSearch.Move.DROP && next.move != PathSearch.Move.CLIMB) {
			return false;
		}
		BlockPos block = firstBlocked(node.pos, next);
		if (block == null || !facing(node.pos) || !facing(block) || terrain.aimAt(block, null) == null
				|| hands.dig(block) != Hands.Result.BUSY) {
			return false;
		}
		opened = next.pos;
		waited = 0;
		controls.forward = facing(node.pos);
		return true;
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
		var info = player.connection.getPlayerInfo(player.getUUID());
		return ++waited <= LOOSE_WAIT + (info == null ? 0 : Math.clamp(info.getLatency() / 50, 0, 20));
	}

	/** With lag the server may put back what was dug for the step before, and the player in front of it. */
	private BlockPos putBack(BlockPos from, BlockPos to) {
		double left = Math.hypot(to.getX() + 0.5 - player.getX(), to.getZ() + 0.5 - player.getZ());
		boolean before = left > Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ()) + 0.5;
		return index > 1 && before ? first(from.above(), from) : null;
	}

	private boolean facing(BlockPos pos) {
		return Math.abs(Mth.wrapDegrees(yawTo(pos) - player.getYRot())) < 12;
	}

	/** The next block of this step that still has to be dug out. */
	private BlockPos firstBlocked(BlockPos from, PathSearch.Node node) {
		BlockPos to = node.pos;
		switch (node.move) {
			case WALK, DIAGONAL -> {
				return first(to.above(), to);
			}
			case CLIMB -> {
				return player.getY() > to.getY() - 0.3 ? first(to.above(), to) : first(from.above(2), to.above(), to);
			}
			case DROP -> {
				for (int y = from.getY() + 1; y >= to.getY(); y--) {
					BlockPos pos = new BlockPos(to.getX(), y, to.getZ());
					if (solid(pos)) {
						return pos;
					}
				}
				return null;
			}
			case DIG_DOWN -> {
				return first(to);
			}
			case PILLAR -> {
				BlockPos above = first(from.above(2));
				return above == null && terrain.occupied(from) ? from : above;
			}
			default -> {
				return null;
			}
		}
	}

	private BlockPos first(BlockPos... positions) {
		for (BlockPos pos : positions) {
			if (solid(pos)) {
				return pos;
			}
		}
		return null;
	}

	private boolean solid(BlockPos pos) {
		return !terrain.passable(pos) && !terrain.water(pos) && !terrain.door(pos);
	}

	/** Jump and place a block underneath. */
	private Hands.Result pillar(BlockPos from, BlockPos to) {
		if (terrain.floor(from) && player.onGround() && player.getY() > to.getY() - 0.2) {
			terrain.placed.add(from.immutable());
			index++;
			stuck = 0;
			return Hands.Result.BUSY;
		}
		if (bag.count(scaffold) == 0) {
			return replan();
		}
		if (player.onGround() && path.get(index - 1).move != PathSearch.Move.PILLAR && hold.getAsBoolean()) {
			stuck = 0;
			return Hands.Result.BUSY;
		}
		if (player.onGround() && !center(from, 0.2)) {
			return Hands.Result.BUSY;
		}
		boolean ready = hands.free() && bag.equip(scaffold);
		Controls.turn(player, player.getYRot(), 90f);
		if (!ready) {
			return Hands.Result.BUSY;
		}
		controls.jump = true;
		if (player.getY() >= to.getY() + 0.02 && !terrain.floor(from)) {
			// Grass or leaf litter hides the ground below it. A click on that puts the block in its place.
			boolean covered = !terrain.state(from).isAir() && terrain.state(from).canBeReplaced() && terrain.aimAt(from.below(), Direction.UP) == null;
			hands.useOn(covered ? from : from.below(), Direction.UP, scaffold);
		}
		return Hands.Result.BUSY;
	}

	private boolean arrived(BlockPos to) {
		double dx = to.getX() + 0.5 - player.getX();
		double dz = to.getZ() + 0.5 - player.getZ();
		boolean settled = player.onGround() || player.isInWater();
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
		controls.forward = Controls.turn(player, yawTo(to), 20f);
	}

	private float yawTo(BlockPos to) {
		Vec3 eye = player.getEyePosition();
		return (float) Math.toDegrees(Math.atan2(to.getZ() + 0.5 - eye.z, to.getX() + 0.5 - eye.x)) - 90f;
	}
}
