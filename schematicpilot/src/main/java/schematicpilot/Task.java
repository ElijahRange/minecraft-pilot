package schematicpilot;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

/** One job. Runs a little every tick until it calls finish(). */
abstract class Task {
	/** Dropped things lie close by, so a longer search only means that there is no way. */
	static final int ITEM_NODES = 3000;
	private static final int COLLECT_LIMIT = 200;
	private static final int MAX_APPROACHES = 4;

	protected final Pilot pilot;
	protected final Terrain terrain;
	protected final Bag bag;
	protected final Hands hands;
	protected final Walker walker;

	private final Set<Integer> skippedItems = new HashSet<>();
	private ItemEntity item;
	private int itemTicks;
	private BlockPos approaching;
	private int approaches;
	private String result;

	Task(Pilot pilot) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.hands = pilot.hands;
		this.walker = pilot.walker;
	}

	/** Returns a reason the task cannot start, or null when everything is ready. */
	String check() {
		return null;
	}

	abstract void tick();

	abstract String status();

	/** The name under which another version of this mod can go on with it from this moment, or null while something is half done. */
	String resumes() {
		return null;
	}

	/** Tasks that run for hours rest and heal when hurt instead of giving up early. */
	boolean longRunning() {
		return false;
	}

	/** Something is lost while it waits, so it does not wait for the morning. */
	boolean hurries() {
		return false;
	}

	/** The task opens chests and the like itself, so it carries on while such a window is open. */
	boolean usesScreen() {
		return false;
	}

	/** What to do after dying, or null to leave it at that. */
	Recovery.Trip trip() {
		return null;
	}

	/** What goes on from there when it has gone through a portal, or null. */
	java.util.function.Function<Pilot, Task> across() {
		return null;
	}

	/** What follows once this task has finished, or null. */
	java.util.function.Function<Pilot, Task> followedBy() {
		return null;
	}

	/** Asked every few seconds once it has ended with something missing: how to go on, when some of that has come, or null. */
	java.util.function.Function<Pilot, Task> again() {
		return null;
	}

	/** What it could go on with, for the player to read, or null. */
	String waitsFor() {
		return null;
	}

	/** Something of the player's own that still stands somewhere when the task ends, or null. */
	String leftBehind() {
		return null;
	}

	/** Called once when the task ends for any reason. */
	void stopped() {
	}

	final String result() {
		return result;
	}

	protected final void finish(String message) {
		result = message;
	}

	/** On the way to a dropped item, so collect() has to be the one that moves the player. */
	protected final boolean collecting() {
		return item != null;
	}

	/** What it may put down on the way to a dropped item, or null for nothing. */
	protected Predicate<ItemStack> bridge() {
		return null;
	}

	/** Whether something that lies here is worth going to. */
	protected boolean fetches(BlockPos lies) {
		return true;
	}

	/** From somewhere else there may be a way to what it has given up. */
	private static final int FRESH = 10;
	/** Blocks it walks in a tick. */
	private static final double STEP = 0.25;

	protected final void lookAgain() {
		skippedItems.clear();
	}

	/** Walks to dropped items nearby. Returns true while there is still something to fetch. */
	protected final boolean collect(Predicate<ItemStack> wanted, double radius) {
		if (item != null && item.isAlive() && !fits(item.getItem())) {
			// The bag has filled up on the way there. It would stand on it until the time is up, and then on the next one.
			item = null;
			walker.cancel();
		}
		if (item != null) {
			if (!item.isAlive() || ++itemTicks > COLLECT_LIMIT) {
				if (item.isAlive()) {
					skippedItems.add(item.getId());
				}
				item = null;
				walker.cancel();
				return true;
			}
			if (walker.active() && walker.tick() == Hands.Result.FAILED) {
				BlockPos lies = item.blockPosition();
				Pilot.debug("no way to the " + Bag.id(item.getItem()) + " at " + lies.toShortString() + " on " + Terrain.id(terrain.state(lies.below())) + ", under "
						+ Terrain.id(terrain.state(lies.above())) + ", from " + terrain.feet().toShortString());
				// Whatever lies beside it is just as far out of reach.
				terrain.level.getEntitiesOfClass(ItemEntity.class, item.getBoundingBox().inflate(1.5)).forEach(e -> skippedItems.add(e.getId()));
				skippedItems.add(item.getId());
				item = null;
			} else if (!walker.active() && itemTicks % 20 == 0) {
				walker.start(PathSearch.at(rests(terrain, item)), true, bridge(), ITEM_NODES);
			}
			return true;
		}
		List<ItemEntity> items = terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(radius),
				e -> e.isAlive() && !skippedItems.contains(e.getId()) && wanted.test(e.getItem()) && fits(e.getItem()) && fetches(e.blockPosition()));
		if (items.isEmpty()) {
			return false;
		}
		if (items.stream().anyMatch(Task::lies)) {
			items = items.stream().filter(Task::lies).toList();
		} else {
			// All of it is still coming down, and nobody can walk to where it is right now.
			return true;
		}
		// For half a second after it falls nobody can pick it up, so one a few steps further on may be there sooner.
		item = items.stream().min(Comparator.comparingDouble(e -> Math.max(Math.sqrt(e.distanceToSqr(terrain.player)), (FRESH - e.tickCount) * STEP))).orElseThrow();
		itemTicks = 0;
		walker.start(PathSearch.near(rests(terrain, item)), true, bridge(), ITEM_NODES);
		return true;
	}

	private static final int FALLS = 60;

	static boolean lies(ItemEntity item) {
		return item.onGround() || item.isInWater() || item.isInLava() || item.tickCount > FALLS;
	}

	/** Where to stand for it. On the edge of a block its middle is over the hole beside it, where nobody can. */
	static BlockPos rests(Terrain terrain, ItemEntity item) {
		BlockPos pos = item.blockPosition();
		if (!item.onGround() || terrain.floor(pos.below())) {
			return pos;
		}
		AABB box = item.getBoundingBox();
		for (BlockPos on : BlockPos.betweenClosed(BlockPos.containing(box.minX, pos.getY(), box.minZ), BlockPos.containing(box.maxX, pos.getY(), box.maxZ))) {
			if (terrain.passable(on) && terrain.floor(on.below())) {
				return on.immutable();
			}
		}
		return pos;
	}

	/** From somewhere else there may be a way to what was given up before. */
	protected final void lookAnew() {
		skippedItems.clear();
	}

	/** For a shulker box it makes room once it is there. */
	private boolean fits(ItemStack stack) {
		return BoxTask.box(stack) || bag.room(stack.getItem()) > 0;
	}

	/** Walks into position for a block. Returns false when several tries at the same block did not help. */
	protected final boolean approach(BlockPos block, PathSearch.Goal goal, boolean dig, Predicate<ItemStack> scaffold) {
		return approach(block, goal, dig, scaffold, 0);
	}

	protected final boolean approach(BlockPos block, PathSearch.Goal goal, boolean dig, Predicate<ItemStack> scaffold, int nodes) {
		if (!block.equals(approaching)) {
			approaching = block.immutable();
			approaches = 0;
		}
		if (++approaches > MAX_APPROACHES) {
			approaching = null;
			return false;
		}
		walker.start(goal, dig, scaffold, nodes);
		return true;
	}

	protected final BlockPos nearest(Iterable<BlockPos> positions) {
		BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		for (BlockPos pos : positions) {
			double distance = pos.distToCenterSqr(terrain.player.position());
			if (distance < bestDistance) {
				bestDistance = distance;
				best = pos;
			}
		}
		return best;
	}
}
