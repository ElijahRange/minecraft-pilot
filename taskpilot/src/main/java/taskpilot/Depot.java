package taskpilot;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The chests at the top, what is known to be in them, and the way from the shulker boxes into them. It puts one box down after the
 * other, moves everything out of it into the chests by way of the bag, and takes the box along again. When every chest is full, it
 * puts down those that the player carries.
 */
final class Depot {
	/** Same as in Base, so that it finds the chests again that it puts down. */
	private static final int AROUND = 8;
	private static final int AROUND_Y = 3;
	/** A box left standing this near was put down here. */
	private static final int NEAR = 14;
	private static final int NEAR_Y = 7;
	private static final int KEEP_COAL = 16;
	private static final int MAX_CLICKS = 150;
	/** Every so many visits it looks into a chest again that it remembers as full. */
	private static final int LOOK_AGAIN = 4;
	private static final int TRIES = 3;
	private static final int PUT_LIMIT = 200;
	/** These do something when they are clicked. */
	private static final Set<String> TOUCHY = Set.of("loom", "note_block", "respawn_anchor", "target");
	/** Good for crafting, or for the next chest. */
	private static final Set<String> USEFUL = Set.of("stick", "crafting_table", "chest", "barrel", "iron_ingot", "wheat", "torch", "bucket", "water_bucket");

	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final Boxes boxes;
	private final Base base;
	private final AreaTask home;
	private final Packer packer;
	/** What the player had along at the start. Those kinds stay in the bag. */
	private final Set<String> own;
	/** What was in each chest when it was last looked into, with an empty stack for every free slot. */
	private final Map<BlockPos, List<ItemStack>> seen = new HashMap<>();
	private final Map<BlockPos, Integer> lookedAt = new HashMap<>();
	private int visit;
	/** Those that didn't open this time. */
	private final Set<BlockPos> shut = new HashSet<>();
	private BlockPos target;
	private int clicks;
	/** Places where a box or a chest did not work out. */
	private final Set<BlockPos> bad = new HashSet<>();
	private BlockPos heading;
	/** Would also put a box where it is in the way for a moment. */
	private boolean anywhere;
	private int before = -1;
	private int tries;
	private boolean full;
	private boolean stranded;
	/** Where the next chest goes. */
	private BlockPos next;
	private int putTicks;
	private int puts;

	Depot(Pilot pilot, Base base, AreaTask home) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.boxes = pilot.boxes;
		this.base = base;
		this.home = home;
		this.own = bag.kinds(s -> true);
		this.packer = new Packer(pilot, home, new Packer.Place() {
			@Override
			public boolean mine(BlockPos pos) {
				return here(pos);
			}

			@Override
			public boolean free(BlockPos pos) {
				return good(pos) && (anywhere || !cuts(pos));
			}

			@Override
			public float away() {
				return terrain.player.getYRot();
			}

			@Override
			public boolean bears(BlockPos pos) {
				return Depot.this.bears(pos);
			}

			@Override
			public boolean hauls() {
				return true;
			}
		}, false);
	}

	static boolean chest(ItemStack stack) {
		String id = Bag.id(stack);
		return id.equals("chest") || id.equals("barrel");
	}

	private boolean here(BlockPos pos) {
		return !home.inPit(pos) && PathSearch.flat(pos, base.middle) <= NEAR && Math.abs(pos.getY() - base.middle.getY()) <= NEAR_Y;
	}

	/** One of its boxes still stands up there, from a job that was stopped or a visit that was cut short. */
	boolean boxOut() {
		return Packer.standing() != null && here(Packer.standing());
	}

	/** Every chest is full, and something is left that should go in. */
	boolean full() {
		return full;
	}

	/** There is no place to put a box down, so they can only go into the chests as they are. */
	boolean stranded() {
		return stranded;
	}

	// ---- What is in the chests ----

	void begin() {
		cancel();
		visit++;
		shut.clear();
		bad.clear();
		anywhere = false;
		before = -1;
		tries = 0;
		puts = 0;
		full = false;
		stranded = false;
	}

	/** For the chest that is open now. */
	void look(BlockPos chest) {
		seen.put(chest, boxes.boxSlots().stream().map(s -> s.getItem().copy()).toList());
		lookedAt.put(chest, visit);
	}

	void shut(BlockPos chest) {
		shut.add(chest);
	}

	/** Null when it has not looked into it yet, or not for a while. */
	List<ItemStack> inside(BlockPos chest) {
		return visit - lookedAt.getOrDefault(chest, -LOOK_AGAIN) >= LOOK_AGAIN ? null : seen.get(chest);
	}

	/** How many of something are in all the chests together, as far as it knows. */
	int count(Predicate<ItemStack> wanted) {
		return base.chests.stream().filter(seen::containsKey).flatMap(chest -> seen.get(chest).stream()).filter(s -> !s.isEmpty() && wanted.test(s)).mapToInt(ItemStack::getCount).sum();
	}

	private static boolean started(ItemStack there, ItemStack stack) {
		return ItemStack.isSameItemSameComponents(there, stack) && there.getCount() < there.getMaxStackSize();
	}

	static boolean fits(List<ItemStack> inside, ItemStack stack) {
		return inside.stream().anyMatch(there -> there.isEmpty() || started(there, stack));
	}

	/** Where to go with this: to a stack that is not full yet, or else to the first chest with a free slot. */
	private BlockPos chestFor(List<ItemStack> load) {
		BlockPos first = null;
		for (BlockPos chest : base.chests) {
			List<ItemStack> inside = seen.get(chest);
			if (shut.contains(chest)) {
				continue;
			}
			if (inside != null && load.stream().anyMatch(s -> s.getCount() < s.getMaxStackSize() && inside.stream().anyMatch(there -> started(there, s)))) {
				return chest;
			}
			if (first == null && (inside == null || load.stream().anyMatch(s -> fits(inside, s)))) {
				first = chest;
			}
		}
		// Somebody may have taken something out since.
		return first != null ? first : base.chests.stream().filter(chest -> !shut.contains(chest) && lookedAt.getOrDefault(chest, 0) != visit).findFirst().orElse(null);
	}

	private boolean room() {
		return bag.count(Depot::chest) > 0 || base.chests.stream().anyMatch(chest -> !shut.contains(chest)
				&& (lookedAt.getOrDefault(chest, 0) != visit || seen.get(chest).stream().anyMatch(ItemStack::isEmpty)));
	}

	// ---- From the bag into the chests ----

	/** Belongs in the chests: what was dug beyond what it climbs with, and what it picked up on the way. */
	boolean goes(ItemStack stack) {
		if (base.furnace != null && Bag.id(stack).equals("coal") && bag.count(s -> Bag.id(s).equals("coal")) - stack.getCount() < KEEP_COAL) {
			return false;
		}
		return packer.goes(stack) || stray(stack);
	}

	/** Flowers, seeds and the like would fill the bag up over the hours. */
	private boolean stray(ItemStack stack) {
		String id = Bag.id(stack);
		return !own.contains(id) && !stack.isDamageableItem() && !Bag.food(stack) && !Bag.lastResort(stack) && !Packer.box(stack) && !USEFUL.contains(id)
				&& !Crafter.log(stack) && !Crafter.plank(stack);
	}

	Hands.Result stow() {
		return stow(this::goes);
	}

	/** Puts everything like this from the bag into the chests. FAILED: no chest has room for the rest. */
	Hands.Result stow(Predicate<ItemStack> which) {
		if (next != null) {
			putDown();
			return Hands.Result.BUSY;
		}
		if (target == null) {
			List<ItemStack> load = terrain.player.getInventory().getNonEquipmentItems().stream().filter(s -> !s.isEmpty() && which.test(s)).toList();
			if (load.isEmpty()) {
				return Hands.Result.DONE;
			}
			target = chestFor(load);
			clicks = 0;
			if (target == null) {
				boxes.close();
				next = puts < TRIES && bag.count(Depot::chest) > 0 ? spot(true) : null;
				putTicks = 0;
				return next == null ? Hands.Result.FAILED : Hands.Result.BUSY;
			}
		}
		switch (boxes.open(target)) {
			case FAILED -> {
				shut.add(target);
				target = null;
			}
			case BUSY -> { }
			case DONE -> {
				if (!boxes.ready()) {
					return Hands.Result.BUSY;
				}
				Slot out = clicks < MAX_CLICKS ? out(which) : null;
				if (out != null) {
					boxes.click(out, 0, ContainerInput.QUICK_MOVE);
					clicks++;
					return Hands.Result.BUSY;
				}
				if (clicks >= MAX_CLICKS) {
					Pilot.debug("the chest at " + target + " doesn't take it");
					shut.add(target);
				}
				look(target);
				boxes.close();
				target = null;
			}
		}
		return Hands.Result.BUSY;
	}

	/** Ore and gems first, in case that is the last of the room. */
	private Slot out(Predicate<ItemStack> which) {
		Slot ore = Boxes.find(boxes.bagSlots(), s -> Packer.ore(s) && which.test(s) && boxes.roomFor(s));
		return ore != null ? ore : Boxes.find(boxes.bagSlots(), s -> which.test(s) && boxes.roomFor(s));
	}

	// ---- One more chest ----

	private void putDown() {
		if (terrain.state(next).getBlock() instanceof ChestBlock || Terrain.id(terrain.state(next)).equals("barrel")) {
			Pilot.debug("put down a chest at " + next);
			// It may be one half of a bigger one now.
			for (Direction side : Direction.Plane.HORIZONTAL) {
				seen.remove(next.relative(side));
				lookedAt.remove(next.relative(side));
			}
			next = null;
			base.scan();
			return;
		}
		if (++putTicks > PUT_LIMIT || !terrain.state(next).isAir()) {
			puts++;
			bad.add(next);
			next = null;
			pilot.walker.cancel();
			return;
		}
		if (pilot.walker.active()) {
			if (pilot.walker.tick() == Hands.Result.FAILED) {
				putTicks = PUT_LIMIT;
			}
			return;
		}
		if (terrain.aimAt(next.below(), Direction.UP) == null || pilot.hands.useOn(next.below(), Direction.UP, Depot::chest) == Hands.Result.FAILED) {
			pilot.walker.start(PathSearch.see(terrain, next.below(), Direction.UP, true), false, null);
		}
	}

	// ---- Boxes ----

	/** Call every tick. DONE: everything is in the chests. FAILED: something is left, see full and stranded. */
	Hands.Result tick() {
		boxes.quick = true;
		if (packer.busy()) {
			packer.tick();
			if (!packer.busy()) {
				tries = bag.count(Packer::loaded) >= before ? tries + 1 : 0;
				before = -1;
			}
			return Hands.Result.BUSY;
		}
		if (heading != null && pilot.walker.active()) {
			if (pilot.walker.tick() == Hands.Result.FAILED) {
				bad.add(heading);
				heading = null;
			}
			return Hands.Result.BUSY;
		}
		if (target == null && next == null && packer.recover()) {
			before = Integer.MAX_VALUE;
			return Hands.Result.BUSY;
		}
		switch (stow()) {
			case BUSY -> {
				return Hands.Result.BUSY;
			}
			case FAILED -> {
				full = true;
				return end(Hands.Result.FAILED);
			}
			default -> { }
		}
		before = bag.count(Packer::loaded);
		if (before == 0) {
			return end(Hands.Result.DONE);
		}
		if (packer.rejected() || !room()) {
			full = true;
			return end(Hands.Result.FAILED);
		}
		if (tries >= TRIES) {
			Pilot.debug("emptying the boxes does not work here");
			stranded = true;
			return end(Hands.Result.FAILED);
		}
		if (packer.hasSpot()) {
			heading = null;
			packer.unload(this::stow);
			return Hands.Result.BUSY;
		}
		if (heading != null) {
			// It stands there and still can't put one down.
			bad.add(heading);
		}
		heading = spot(false);
		if (heading != null) {
			pilot.walker.start(PathSearch.see(terrain, heading.below(), Direction.UP, true), false, null);
		} else if (!anywhere) {
			anywhere = true;
			bad.clear();
		} else {
			Pilot.debug("no place for a box near " + base.middle);
			stranded = true;
			return end(Hands.Result.FAILED);
		}
		return Hands.Result.BUSY;
	}

	private Hands.Result end(Hands.Result result) {
		cancel();
		// What changed while a chest was being closed never arrived.
		bag.resync();
		return result;
	}

	void cancel() {
		boxes.quick = false;
		packer.drop();
		target = null;
		next = null;
		heading = null;
	}

	// ---- Where ----

	/** The best place for a box, or for a chest that stays. Null when there is none. */
	private BlockPos spot(boolean stays) {
		BlockPos best = null;
		double bestScore = Double.MAX_VALUE;
		for (BlockPos pos : BlockPos.betweenClosed(base.middle.offset(-AROUND, -AROUND_Y, -AROUND), base.middle.offset(AROUND, AROUND_Y, AROUND))) {
			if (bad.contains(pos) || !good(pos) || (stays || !anywhere) && cuts(pos) || stays && besidePit(pos)) {
				continue;
			}
			double score = Math.sqrt(pos.distSqr(terrain.feet())) / (stays ? 4 : 1);
			BlockPos chest = base.chests.stream().min(java.util.Comparator.comparingDouble(pos::distSqr)).orElse(null);
			score += chest == null ? 0 : Math.sqrt(pos.distSqr(chest));
			if (score < bestScore) {
				bestScore = score;
				best = pos.immutable();
			}
		}
		return best;
	}

	private boolean good(BlockPos pos) {
		if (home.area.contains(pos) || !terrain.state(pos).isAir() || !terrain.state(pos.above()).isAir() || !bears(pos.below()) || home.stairs(pos.below())) {
			return false;
		}
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockState beside = terrain.state(pos.relative(side));
			if (beside.getBlock() instanceof DoorBlock || beside.is(BlockTags.BEDS)) {
				return false;
			}
		}
		return true;
	}

	private boolean besidePit(BlockPos pos) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			if (home.area.contains(pos.relative(side))) {
				return true;
			}
		}
		return false;
	}

	/** A full block that does nothing when it is clicked. */
	private boolean bears(BlockPos pos) {
		BlockState state = terrain.state(pos);
		String id = Terrain.id(state);
		return state.isCollisionShapeFullBlock(terrain.level, pos) && !state.hasBlockEntity() && !state.is(BlockTags.ICE) && !TOUCHY.contains(id) && !id.endsWith("_table");
	}

	/** Whether something standing here would be in the way: what is around it hangs together only through this place. */
	private boolean cuts(BlockPos pos) {
		int[][] ring = {{0, -1}, {1, -1}, {1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}};
		boolean[] open = new boolean[ring.length];
		int first = -1;
		for (int i = 0; i < ring.length; i++) {
			BlockPos beside = pos.offset(ring[i][0], 0, ring[i][1]);
			open[i] = walkable(beside) && walkable(beside.above());
			first = open[i] ? first : i;
		}
		if (first < 0) {
			return false;
		}
		int parts = 0;
		boolean part = false;
		for (int n = 1; n <= ring.length; n++) {
			int i = (first + n) % ring.length;
			// Only from the four sides one could have come through here. They are the even ones.
			if (!open[i]) {
				part = false;
			} else if (i % 2 == 0 && !part) {
				part = true;
				parts++;
			}
		}
		return parts > 1;
	}

	private boolean walkable(BlockPos pos) {
		return terrain.passable(pos) || terrain.door(pos);
	}
}
