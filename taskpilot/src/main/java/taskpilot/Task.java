package taskpilot;

import java.util.HashSet;
import java.util.Set;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

/** One job. Runs a little every tick until it calls finish(). */
abstract class Task {
	private static final int COLLECT_LIMIT = 200;
	/** For a long way round, as long as it is still walking. */
	private static final int COLLECT_FAR = 600;
	private static final int MAX_APPROACHES = 4;
	private static final int FALLS = 64;
	/** Things this close to the side of where it stands get picked up. */
	private static final double PICKED_UP_FROM = 1.2;
	/** Something that keeps moving, in a stream maybe, is not worth more tries than this. */
	private static final int MAX_FETCHES = 3;

	protected final Pilot pilot;
	protected final Terrain terrain;
	protected final Bag bag;
	protected final Hands hands;
	protected final Walker walker;

	/** What it couldn't fetch, where that was, and how often it has tried. */
	private record Skipped(BlockPos pos, int times) {}

	private final Map<Integer, Skipped> skippedItems = new HashMap<>();
	/**
	 * For a job that is about what lies there: goes again for something it couldn't get at once when it has moved, like from
	 * the leaves to the ground, takes long ways, and fetches what floats in water from on top of it.
	 */
	protected boolean thorough;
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

	/** Something the player should know when it starts, or null. */
	String warning() {
		return null;
	}

	/** Blocks this task is there to break, besides natural ground. */
	Predicate<BlockPos> breakable() {
		return p -> false;
	}

	abstract void tick();

	abstract String status();

	/**
	 * What another version of the mod needs to go on with this job, or null when it can't, or not at this moment. Only types of Java and of
	 * the game: the other version has classes of its own.
	 */
	Map<String, Object> resumes() {
		return null;
	}

	/** The rest of what {@link #resumes} said, after the job has been made anew. */
	void takeOver(Map<String, Object> left) { }

	@SuppressWarnings("unchecked")
	static <T> Set<T> set(Map<String, Object> left, String name) {
		return left.get(name) instanceof Set<?> known ? new HashSet<>((Set<T>) known) : new HashSet<>();
	}

	/** Tasks that run for hours rest and heal when hurt instead of giving up early. */
	boolean longRunning() {
		return false;
	}

	/** Looks after its own safety and food, so nothing else moves the player meanwhile. */
	boolean selfReliant() {
		return false;
	}

	/** Flying. It has to go on every tick, whatever screen is open. */
	boolean aloft() {
		return false;
	}

	/** Below this much health it leaves the world. Negative for the usual limit. */
	float healthLimit() {
		return -1;
	}

	/** Called once when it ends for whatever reason. */
	void stopped() {
	}

	/** Whether to dig in and heal when monsters get the better of the player. */
	boolean digsIn() {
		return longRunning();
	}

	/** Blocks that must stay even when it digs in to save the player's life. */
	boolean keeps(BlockPos pos) {
		return false;
	}

	/** Called every tick while the player is in bed. */
	void asleep() {
	}

	/** Called every tick while the player is not in bed. */
	void awake() {
	}

	final String result() {
		return result;
	}

	protected final void finish(String message) {
		result = message;
	}

	/** What lies higher up than this is left there. */
	protected double collectBelow = Double.MAX_VALUE;

	/** What it may put down on the way to a dropped item, or null for nothing. */
	protected Predicate<ItemStack> bridge() {
		return null;
	}

	/** Walks to dropped items nearby. Returns true while there is still something to fetch. */
	protected final boolean collect(Predicate<ItemStack> wanted, double radius) {
		return collect(wanted, radius, radius);
	}

	/** Whether something like this lies nearby that it hasn't given up on. */
	protected final boolean lies(Predicate<ItemStack> wanted, double radius) {
		return !terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(radius),
				e -> e.isAlive() && !skipped(e) && wanted.test(e.getItem())).isEmpty();
	}

	/** How many of something lie nearby, without what it has given up on. */
	protected final int lying(Predicate<ItemStack> wanted, double radius, double height) {
		return terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(radius, height, radius),
				e -> e.isAlive() && !skipped(e) && wanted.test(e.getItem())).stream().mapToInt(e -> e.getItem().getCount()).sum();
	}

	private boolean skipped(ItemEntity item) {
		Skipped before = skippedItems.get(item.getId());
		return before != null && (!thorough || before.times >= MAX_FETCHES || before.pos.equals(item.blockPosition()));
	}

	private void skip(ItemEntity item) {
		if (thorough) {
			Pilot.debug("gives up on " + Bag.id(item.getItem()) + " at " + item.blockPosition() + " after " + itemTicks + " ticks, on " + Terrain.id(terrain.state(item.blockPosition().below())));
		}
		Skipped before = skippedItems.get(item.getId());
		skippedItems.put(item.getId(), new Skipped(item.blockPosition(), before == null ? 1 : before.times + 1));
	}

	/** Things that couldn't be fetched before may be within reach now. */
	protected final void retrySkippedItems() {
		skippedItems.clear();
	}

	protected final boolean collect(Predicate<ItemStack> wanted, double radius, double height) {
		if (item != null && item.isAlive() && !wanted.test(item.getItem())) {
			// The bag has filled up on the way there. It would stand on it until the time is up.
			item = null;
			walker.cancel();
		}
		if (item != null) {
			if (!item.isAlive() || ++itemTicks > (thorough && walker.active() ? COLLECT_FAR : COLLECT_LIMIT)) {
				if (item.isAlive()) {
					skip(item);
				}
				item = null;
				walker.cancel();
				return true;
			}
			if (walker.active() && walker.tick() == Hands.Result.FAILED) {
				skip(item);
				item = null;
			} else if (!walker.active() && itemTicks % 20 == 0) {
				walker.start(PathSearch.at(lands(item)), true, bridge());
			}
			return true;
		}
		List<ItemEntity> items = terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(radius, height, radius),
				e -> e.isAlive() && e.getY() < collectBelow && !skipped(e) && wanted.test(e.getItem()));
		if (items.isEmpty()) {
			return false;
		}
		item = items.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(terrain.player))).orElseThrow();
		itemTicks = 0;
		walker.start(PathSearch.near(lands(item)), true, bridge());
		return true;
	}

	/** On the edge of a block its middle is over the hole beside it, where nobody can stand. */
	private BlockPos rests(ItemEntity item, BlockPos pos) {
		AABB box = item.getBoundingBox();
		for (BlockPos on : BlockPos.betweenClosed(BlockPos.containing(box.minX, pos.getY(), box.minZ), BlockPos.containing(box.maxX, pos.getY(), box.maxZ))) {
			if (terrain.passable(on) && terrain.floor(on.below())) {
				return on.immutable();
			}
		}
		return pos;
	}

	/** It lies on top of a chest or a slab, and nobody can stand in there. From close beside it gets picked up as well. */
	private BlockPos beside(ItemEntity item, BlockPos pos) {
		BlockPos best = pos;
		double closest = PICKED_UP_FROM;
		for (BlockPos near : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
			double away = Math.max(Math.abs(near.getX() + 0.5 - item.getX()), Math.abs(near.getZ() + 0.5 - item.getZ()));
			if (away < closest && terrain.passable(near) && terrain.passable(near.above()) && terrain.floor(near.below())) {
				closest = away;
				best = near.immutable();
			}
		}
		return best;
	}

	/** Where it comes to rest. While it is still falling there is mostly no way to where it is right now. */
	private BlockPos lands(ItemEntity item) {
		BlockPos pos = item.blockPosition();
		if (item.onGround()) {
			return !terrain.passable(pos) ? beside(item, pos) : terrain.floor(pos.below()) ? pos : rests(item, pos);
		}
		if (thorough && terrain.rides && terrain.water(pos)) {
			while (terrain.water(pos)) {
				pos = pos.above();
			}
			return pos;
		}
		for (int fall = 0; fall < FALLS && terrain.loaded(pos.below()) && terrain.passable(pos.below()); fall++) {
			pos = pos.below();
		}
		return pos;
	}

	/** Walks into position for a block. Returns false when several tries at the same block did not help. */
	protected final boolean approach(BlockPos block, PathSearch.Goal goal, boolean dig, Predicate<ItemStack> scaffold) {
		if (!block.equals(approaching)) {
			approaching = block.immutable();
			approaches = 0;
		}
		if (++approaches > MAX_APPROACHES) {
			approaching = null;
			return false;
		}
		walker.start(goal, dig, scaffold);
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
