package taskpilot;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.phys.AABB;

/**
 * Packs what was dug into the shulker boxes the player carries: puts one down, moves everything in and takes it along
 * again. When clearing chunks, everything in them goes into the chests at the top once they are full, see Depot, and it
 * takes the same boxes down again.
 */
final class Packer {
	private enum Step { NONE, TOSS, NICHE, PLACE, FILL, EMPTY, CARRY, TAKE, FETCH }

	/** What the job it packs for knows about the ground. */
	interface Place {
		/** A box still standing here was put down for this job. */
		boolean mine(BlockPos pos);

		/** A box may stand here. */
		boolean free(BlockPos pos);

		/** Which way to throw things out so that they don't come straight back. */
		float away();

		/** Room for the box may be dug out of the rock. */
		default boolean digs() {
			return false;
		}

		/** A box may stand on this too, besides natural ground and what it climbs with. */
		default boolean bears(BlockPos pos) {
			return false;
		}

		/** What is in the boxes gets unloaded at the chests, so nothing is thrown out and full boxes are nothing to worry about. */
		default boolean hauls() {
			return false;
		}
	}

	/** Where the things out of a box go. */
	interface Store {
		/** Call every tick. DONE: the bag is empty enough again. FAILED: there is no room for all of it. */
		Hands.Result tick();
	}

	private static final String SETTING = "pack";
	private static final int BOX_SLOTS = 27;
	/** Packs with no more free slots than this, but see dueWhenFull. */
	static final int LOW = 1;
	private static final int WORTH_IT = 4;
	/** With no slot free the stone would be thrown out next, and a bag full of other things never holds more of it than this. */
	private static final int WORTH_IT_FULL = 2;
	/** When nothing has come into a full bag for so long, what is in it won't grow any more. */
	private static final int SETTLED = 200;
	/** Smaller stacks of ordinary things wait until there are more of them, or every box is half empty. */
	private static final int SMALL = 16;
	private static final int KEEP_LOGS = 16;
	private static final int KEEP_PLANKS = 32;
	/** So many blocks take the player up any tree. */
	private static final int CLIMB = 32;
	private static final int REACH = 3;
	private static final int STEP_LIMIT = 400;
	private static final int RETRY = 1200;
	private static final int RETRY_PLACE = 60;
	private static final int PLACE_TRIES = 20;
	/** How long the box may take to show up as an item after it was mined. */
	private static final int APPEARS = 60;
	private static final int FETCH_RADIUS = 10;
	private static final int WALKS = 4;
	/** Times in a row that packing may come to nothing before it stops counting on the boxes. */
	private static final int GIVE_UP = 8;
	private static final int NICHES = 3;
	/** How long a niche has to stay empty, on top of the lag. The server may put back what was dug a moment too early. */
	private static final int CALM = 10;
	private static final int REFUSALS = 3;
	private static final Set<String> ALSO = Set.of("clay_ball", "flint", "mossy_cobblestone", "obsidian", "ice", "packed_ice", "blue_ice", "snowball",
			"string", "bone", "rail", "cobweb", "glow_lichen", "moss_carpet", "amethyst_block", "raw_iron_block", "raw_copper_block", "iron_chain", "torch");

	/** A box that is still standing there, for when a job ends halfway. */
	private static BlockPos standing;

	/** For another version, which has to know of it. */
	static BlockPos left() {
		return standing;
	}

	static void left(BlockPos pos) {
		standing = pos;
	}

	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final Task task;
	private final Place place;
	/** In a tunnel only ore goes in, because there is far more stone than that, and room for the box may have to be dug. */
	private final boolean tunnel;
	/** The only thing that goes in, or null for whatever comes out of the ground. Boxes with anything else in them stay as they are. */
	private final Predicate<ItemStack> only;
	/** So many of those stay in the bag when there is no dirt or stone to climb with. */
	private final int keep;
	/** What to call that in messages. */
	private final String name;
	private final boolean on = on();
	private Step step = Step.NONE;
	private int ticks;
	private int clicks;
	/** Walks to the box, or failed tries at putting it down. */
	private int walks;
	/** How many boxes the player had with them before this one was put down. */
	private int had;
	private BlockPos spot;
	private long retryAt;
	private boolean saidFull;
	/** How often in a row nothing got packed. */
	private int failures;
	private int held;
	private long heldSince;
	/** How often it dug room for this box. */
	private int niches;
	private int calm;
	/** How often the server took this box back, and whether that has just happened. */
	private int refusals;
	private boolean refused;
	/** Where a box went that never came back. When the server hangs it can turn up there much later. */
	private BlockPos missing;
	/** So many boxes the player has once that one is back. */
	private int complete;
	/** Whether the bag was full, and nothing but what it climbs with could go in. Once the box is out, a slot is free. */
	private boolean pressed;
	private boolean cramped;
	/** Set while it empties a box instead of filling it. */
	private Store store;
	/** The chests are full, so what is in the bag goes back into the box. */
	private boolean returning;
	/** Something is still in the box. */
	private boolean more;
	/** Stacks taken out since the box was last opened, and how often in a row there were none. */
	private int moved;
	private int idle;

	Packer(Pilot pilot, Task task, Place place, boolean tunnel) {
		this(pilot, task, place, tunnel, null, null, 0);
	}

	/** For a job that is after one thing. Nothing else goes in, not even as rubble, and it packs whenever due(int) says it is worth it. */
	Packer(Pilot pilot, Task task, Place place, Predicate<ItemStack> only, String name) {
		this(pilot, task, place, only, name, CLIMB);
	}

	/** keep: how many it holds back to climb with, 0 for what is no good for that. */
	Packer(Pilot pilot, Task task, Place place, Predicate<ItemStack> only, String name, int keep) {
		this(pilot, task, place, false, only, name, keep);
	}

	private Packer(Pilot pilot, Task task, Place place, boolean tunnel, Predicate<ItemStack> only, String name, int keep) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.task = task;
		this.place = place;
		this.tunnel = tunnel;
		this.only = only;
		this.name = name;
		this.keep = keep;
	}

	static boolean on() {
		return Tricks.setting(SETTING);
	}

	static boolean choose(boolean on) {
		return Tricks.set(SETTING, on);
	}

	// ---- What goes in ----

	static boolean box(ItemStack stack) {
		return stack.is(ItemTags.SHULKER_BOXES);
	}

	private static List<ItemStack> contents(ItemStack box) {
		var contents = box.get(DataComponents.CONTAINER);
		return contents == null ? List.of() : contents.nonEmptyItemCopyStream().toList();
	}

	static boolean empty(ItemStack stack) {
		return box(stack) && contents(stack).isEmpty();
	}

	/** Has room, and nothing in it that the player packed for themselves. */
	static boolean usable(ItemStack stack) {
		return box(stack) && contents(stack).size() < BOX_SLOTS && contents(stack).stream().allMatch(Packer::dug);
	}

	/** Filled up by this mod. */
	static boolean full(ItemStack stack) {
		return box(stack) && contents(stack).size() >= BOX_SLOTS && contents(stack).stream().allMatch(Packer::dug);
	}

	/** Something in it, and nothing but what was dug. */
	static boolean loaded(ItemStack stack) {
		return box(stack) && !contents(stack).isEmpty() && contents(stack).stream().allMatch(Packer::dug);
	}

	/** How many of something are in this box. */
	static int inside(ItemStack box, Predicate<ItemStack> wanted) {
		return contents(box).stream().filter(wanted).mapToInt(ItemStack::getCount).sum();
	}

	/** usable and full, for what this one packs. */
	private boolean room(ItemStack stack) {
		return only == null ? usable(stack) : box(stack) && contents(stack).size() < BOX_SLOTS && contents(stack).stream().allMatch(only);
	}

	private boolean done(ItemStack stack) {
		return only == null ? full(stack) : box(stack) && contents(stack).size() >= BOX_SLOTS && contents(stack).stream().allMatch(only);
	}

	/** What comes out of the ground. */
	static boolean dug(ItemStack stack) {
		String id = Bag.id(stack);
		if (stack.isDamageableItem() || Bag.food(stack) || rubbish(stack)) {
			return false;
		}
		return Bag.junk(stack) || Bag.treasure(stack) || ALSO.contains(id) || id.endsWith("terracotta") || id.endsWith("_fence") || id.endsWith("_planks")
				|| stack.is(ItemTags.LOGS) || (stack.getItem() instanceof BlockItem item && Terrain.ground(item.getBlock().defaultBlockState()));
	}

	private static boolean rubbish(ItemStack stack) {
		String id = Bag.id(stack);
		return id.equals("rotten_flesh") || id.equals("stick") || id.endsWith("_sapling");
	}

	static boolean ore(ItemStack stack) {
		return Bag.treasure(stack) || Bag.id(stack).endsWith("_ore");
	}

	/** Without dirt or stone to climb with it takes some of what it packs. */
	private boolean spare(ItemStack stack) {
		return bag.count(Bag::scaffold) >= keep || bag.count(only) - stack.getCount() >= keep;
	}

	private boolean cramped() {
		return only != null && bag.full() && bag.stacks(s -> only.test(s) && spare(s)) == 0;
	}

	/** Dug, and not needed for the work. */
	boolean goes(ItemStack stack) {
		if (only != null) {
			return only.test(stack) && ((step == Step.NONE ? cramped() : cramped) || spare(stack));
		}
		if (!dug(stack) || (tunnel && !ore(stack))) {
			return false;
		}
		if (stack.is(ItemTags.LOGS)) {
			return bag.count(Crafter::log) - stack.getCount() >= KEEP_LOGS;
		}
		if (Crafter.plank(stack)) {
			return bag.count(Crafter::plank) - stack.getCount() >= KEEP_PLANKS;
		}
		return !Bag.junk(stack) || bag.spare(stack);
	}

	/** A few pieces only when their slot is needed. */
	private boolean enough(ItemStack stack) {
		return ore(stack) || stack.getCount() >= SMALL || only != null && (step == Step.NONE ? bag.full() : pressed);
	}

	private int stacks() {
		if (only != null) {
			return bag.stacks(s -> goes(s) && enough(s));
		}
		return (tunnel ? 0 : bag.spareStacks()) + bag.stacks(s -> goes(s) && !Bag.scaffold(s) && !Bag.loose(s) && enough(s));
	}

	/** How many more of the one thing it packs the boxes take, or 0 when packing has turned out not to work. */
	int space() {
		int space = 0;
		for (int i = 0; on && failures < GIVE_UP && i < 36; i++) {
			ItemStack stack = terrain.player.getInventory().getItem(i);
			space += room(stack) ? BOX_SLOTS * 64 - inside(stack, only) : 0;
		}
		return space;
	}

	/** The fullest one that still has room, so they get filled one after the other. */
	private boolean next(ItemStack stack) {
		return room(stack) && bag.stacks(s -> room(s) && contents(s).size() > contents(stack).size()) == 0;
	}

	/** A line for the preview, or null when there are no boxes. */
	static String describe(Bag bag, int blocks) {
		int boxes = bag.stacks(Packer::usable);
		return !on() || boxes == 0 ? null : String.format("Shulker boxes: %d with room, for up to %,d stacks. This gives at most about %,d stacks. More empty ones can go in the chest by the bed.",
				boxes, boxes * BOX_SLOTS, blocks / 64);
	}

	// ---- When ----

	/** For looking into the chests before the first pickaxe trip. */
	boolean wantsBoxes() {
		return on && bag.count(Packer::usable) == 0;
	}

	boolean busy() {
		return step != Step.NONE;
	}

	/** The player has boxes along that this fills, or has filled. */
	boolean active() {
		return on && bag.count(s -> room(s) || done(s)) > 0;
	}

	/** All of those are full. */
	boolean stuffed() {
		return active() && bag.count(this::room) == 0;
	}

	/** There is still room in one of the boxes, and packing works. */
	boolean takes() {
		return on && failures < GIVE_UP && bag.count(this::room) > 0;
	}

	/** Packing would still make room. */
	boolean helps() {
		return takes() && stacks() > 0;
	}

	/** The same, and it needn't wait until it is somewhere else. */
	boolean ready() {
		return helps() && terrain.level.getGameTime() >= retryAt;
	}

	/** Whether there is something to pack, or a box to pick up again. For clearing chunks: not before every single slot is taken. */
	boolean dueWhenFull() {
		return due(0, worthWhenFull());
	}

	/** The bag is full, and there is enough in it for a box. */
	boolean readyWhenFull() {
		return bag.full() && ready() && stacks() >= worthWhenFull();
	}

	/** The bag is full, and there isn't enough in it for a box yet. */
	boolean waits() {
		return bag.full() && takes() && stacks() < worthWhenFull() && bag.count(this::goes) > 0;
	}

	/** One stack is enough when the bag has no room for a second one. */
	private int worthWhenFull() {
		return settled() || bag.stacks(s -> (Bag.scaffold(s) || goes(s)) && s.getCount() < s.getMaxStackSize()) == 0 ? 1 : WORTH_IT_FULL;
	}

	boolean settled() {
		long now = terrain.level.getGameTime();
		int count = bag.count(s -> true);
		if (!bag.full() || count != held) {
			held = count;
			heldSince = now;
		}
		return now - heldSince > SETTLED;
	}

	/** It is moving things into the box, or waiting for it to come back. With the pickaxe in hand it can dig meanwhile. */
	boolean handsFree() {
		return step == Step.FILL || step == Step.FETCH;
	}

	/** The same far away from any chest. Without a single free slot, one stack is worth it. */
	boolean due() {
		return due(LOW, bag.full() ? 1 : WORTH_IT);
	}

	/** The box that it had given up on, once the server says where it is, or null. */
	private BlockPos turnedUp() {
		if (missing != null) {
			for (BlockPos pos : new BlockPos[] {missing, missing.above(), missing.below()}) {
				if (boxAt(pos)) {
					return pos;
				}
			}
		}
		return null;
	}

	/** Where a box lies or stands that did not come back, or null. */
	BlockPos lost() {
		if (missing != null && bag.count(Packer::box) >= complete) {
			missing = null;
		}
		return missing;
	}

	/** For packing before the bag is full: as soon as it is worth it. */
	boolean due(int worth) {
		return due(Integer.MAX_VALUE, bag.full() ? 1 : worth);
	}

	/** Goes for a box that is still standing where it was put down. Returns true when there is one. */
	boolean recover() {
		BlockPos late = turnedUp();
		if (late != null) {
			Pilot.debug("the missing box has turned up at " + late);
			standing = late;
			missing = null;
		}
		if (standing != null && place.mine(standing) && terrain.loaded(standing)) {
			if (boxAt(standing)) {
				spot = standing;
				terrain.box = spot;
				had = bag.count(Packer::box) + 1;
				cramped = false;
				pressed = false;
				clicks = 1;
				enter(Step.TAKE);
				return true;
			}
			standing = null;
		}
		return false;
	}

	private boolean due(int free, int worth) {
		if (recover()) {
			return true;
		}
		if (!on || terrain.level.getGameTime() < retryAt || bag.freeSlots() > free || bag.count(Packer::box) == 0) {
			return false;
		}
		if (only != null && stacks() < worth) {
			return false;
		}
		if (bag.count(this::room) == 0) {
			if (!saidFull && (only != null || bag.count(this::done) > 0)) {
				saidFull = true;
				// The job says so itself once it goes up.
				if (place.hauls() && bag.count(this::done) > 0) {
					return false;
				}
				pilot.say(bag.count(this::done) == 0 ? "None of my shulker boxes is empty or has only " + name + " in it, so I'll carry on until my inventory is full."
						: "All my shulker boxes are full. " + (tunnel || only != null ? "I'll carry on until my inventory is full too."
						: "Until I'm back at the chests I'll throw out spare stone again."));
			}
			return false;
		}
		if (stacks() < worth) {
			return false;
		}
		saidFull = false;
		had = bag.count(Packer::box);
		cramped = cramped();
		pressed = bag.full();
		spot = null;
		clicks = 0;
		niches = 0;
		refusals = 0;
		refused = false;
		// Saplings are for planting.
		enter(only == null ? Step.TOSS : Step.PLACE);
		return true;
	}

	/**
	 * Puts down the next box with something in it and moves all of that into the chests, by way of the bag. Then it takes the
	 * box along again. Returns false when there is none.
	 */
	boolean unload(Store into) {
		if (recover()) {
			return true;
		}
		if (!on || bag.count(Packer::loaded) == 0) {
			return false;
		}
		store = into;
		returning = false;
		more = false;
		idle = 0;
		had = bag.count(Packer::box);
		cramped = false;
		pressed = false;
		spot = null;
		clicks = 0;
		niches = 0;
		refusals = 0;
		refused = false;
		enter(Step.PLACE);
		return true;
	}

	/** The box it unloaded last had to take some of it back. */
	boolean rejected() {
		return returning;
	}

	/** Whether there is a place for a box within reach. */
	boolean hasSpot() {
		return find(true) != null;
	}

	/** Forgets what it was doing. A box that is still out stays known. */
	void drop() {
		step = Step.NONE;
		store = null;
		returning = false;
		terrain.box = null;
	}

	static BlockPos standing() {
		return standing;
	}

	/** For the player, when the job ends with a box still out. */
	static String reminder() {
		return standing == null ? null : "One of your shulker boxes is still at " + standing.toShortString() + ".";
	}

	// ---- Packing ----

	private void enter(Step next) {
		Pilot.debug("packing: " + next + " at " + spot + ", boxes " + bag.count(Packer::box) + " of " + had + ", free slots " + bag.freeSlots());
		step = next;
		ticks = 0;
		walks = 0;
		calm = 0;
		moved = 0;
	}

	private boolean boxAt(BlockPos pos) {
		return pos != null && terrain.state(pos).is(BlockTags.SHULKER_BOXES);
	}

	/** When the block below it was still there for the server, the box ends up on top of that. */
	private void follow() {
		if (spot != null && (step == Step.PLACE || step == Step.FILL || step == Step.EMPTY || step == Step.FETCH) && !boxAt(spot) && boxAt(spot.above())) {
			Pilot.debug("the box is one higher than " + spot);
			spot = spot.above();
			standing = spot;
			terrain.box = spot;
		}
	}

	void tick() {
		ticks++;
		follow();
		switch (step) {
			case TOSS -> {
				if (ticks > STEP_LIMIT || !bag.throwOut(s -> rubbish(s) && (!Bag.lastResort(s) || bag.count(Bag::food) > 0), place.away())) {
					enter(Step.PLACE);
				}
			}
			case NICHE -> niche();
			case PLACE -> place();
			case FILL -> fill();
			case EMPTY -> empty();
			case CARRY -> carry();
			case TAKE -> take();
			case FETCH -> fetch();
			case NONE -> { }
		}
	}

	private void place() {
		if (boxAt(spot)) {
			standing = spot;
			terrain.box = spot;
			enter(store == null ? Step.FILL : Step.EMPTY);
			return;
		}
		if (spot == null || !fits(spot)) {
			spot = find(!place.digs() || niches >= NICHES);
		}
		if (spot == null && (tunnel || only != null) && niches++ < NICHES) {
			spot = tunnel || place.digs() ? wall() : clearing();
			if (spot == null && place.digs()) {
				spot = find(true);
				if (spot != null) {
					return;
				}
				spot = clearing();
			}
			if (spot != null) {
				enter(Step.NICHE);
				return;
			}
		}
		if (spot == null || ticks > STEP_LIMIT || walks > PLACE_TRIES) {
			Pilot.debug("no place for a box near " + terrain.feet());
			failures++;
			// A few blocks further on it may look different.
			later(RETRY_PLACE);
		} else if (pilot.hands.useOn(spot.below(), Direction.UP, store == null ? this::next : Packer::loaded) == Hands.Result.FAILED) {
			walks++;
			spot = null;
		}
	}

	/** Digs room for the box beside the player, one block and the one above it so that it can open. */
	private void niche() {
		if (ticks > STEP_LIMIT) {
			failures++;
			later(RETRY_PLACE);
			return;
		}
		if (!pilot.walker.center(terrain.feet(), 0.15)) {
			return;
		}
		for (BlockPos cell : new BlockPos[] {spot.above(), spot}) {
			if (!terrain.state(cell).isAir()) {
				calm = 0;
				if (pilot.hands.dig(cell) == Hands.Result.FAILED) {
					failures++;
					later(RETRY_PLACE);
				}
				return;
			}
		}
		if (++calm > pilot.boxes.lag() + CALM) {
			enter(Step.PLACE);
		}
	}

	/** Which wall beside the player has room for a box once it is dug out, or null. */
	private BlockPos wall() {
		BlockPos feet = terrain.feet();
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos cell = feet.relative(side);
			if (diggable(cell) && diggable(cell.above()) && !(terrain.state(cell.above(2)).getBlock() instanceof FallingBlock)
					&& terrain.supports(cell.below()) && place.free(cell) && dry(cell) && !(place.digs() && edge(cell))) {
				return cell.immutable();
			}
		}
		return null;
	}

	/** Where only grass or flowers are in the way, or null. */
	private BlockPos clearing() {
		BlockPos feet = terrain.feet();
		BlockPos best = null;
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-REACH, -1, -REACH), feet.offset(REACH, 1, REACH))) {
			if (plant(pos) && plant(pos.above()) && place.free(pos) && terrain.supports(pos.below()) && dry(pos)
					&& !terrain.player.getBoundingBox().intersects(new AABB(pos)) && (best == null || pos.distSqr(feet) < best.distSqr(feet))) {
				best = pos.immutable();
			}
		}
		return best;
	}

	private boolean plant(BlockPos pos) {
		return terrain.state(pos).isAir() || terrain.passable(pos) && terrain.mayBreak(pos);
	}

	private boolean diggable(BlockPos pos) {
		return terrain.state(pos).isAir() || terrain.mayBreak(pos);
	}

	private void later(int wait) {
		retryAt = terrain.level.getGameTime() + wait;
		step = Step.NONE;
	}

	/** Whether the box is gone, or has been open for too long. */
	private boolean over() {
		if (!boxAt(spot)) {
			// Taken back by the server, or something blew it up.
			pilot.boxes.close();
			bag.resync();
			refused = true;
			enter(Step.FETCH);
			return true;
		}
		if (ticks > STEP_LIMIT) {
			pilot.boxes.close();
			enter(Step.TAKE);
			return true;
		}
		return false;
	}

	/** With a box in hand for the server, a click on what it put back there would place that one. */
	private boolean handReady() {
		return pilot.boxes.isOpen() || bag.count(Bag::usablePickaxe) == 0 || bag.equip(Bag::usablePickaxe);
	}

	/** Takes out as much as fits into the bag. */
	private void empty() {
		if (over() || !handReady()) {
			return;
		}
		switch (pilot.boxes.open(spot)) {
			case FAILED -> enter(Step.TAKE);
			case BUSY -> { }
			case DONE -> {
				if (!pilot.boxes.ready()) {
					return;
				}
				Slot next = Boxes.find(pilot.boxes.boxSlots(), s -> true);
				// One slot stays free for what it may pick up meanwhile, unless nothing would get out at all then.
				if (next != null && bag.freeSlots() > (moved == 0 ? 0 : 1)) {
					pilot.boxes.click(next, 0, ContainerInput.QUICK_MOVE);
					clicks++;
					moved++;
					return;
				}
				more = next != null;
				idle = moved == 0 ? idle + 1 : 0;
				pilot.boxes.close();
				enter(idle > REFUSALS ? Step.TAKE : Step.CARRY);
			}
		}
	}

	private void carry() {
		switch (store.tick()) {
			case BUSY -> { }
			case DONE -> enter(more ? Step.EMPTY : Step.TAKE);
			case FAILED -> {
				returning = true;
				enter(Step.FILL);
			}
		}
	}

	private void fill() {
		if (over() || !handReady()) {
			return;
		}
		if (!pilot.boxes.isOpen() && only != null && bag.count(Bag::usablePickaxe) == 0 && bag.count(Bag::weapon) > 0 && !bag.equip(Bag::weapon)) {
			return;
		}
		switch (pilot.boxes.open(spot)) {
			case FAILED -> enter(Step.TAKE);
			case BUSY -> { }
			case DONE -> {
				if (!pilot.boxes.ready()) {
					return;
				}
				Slot next = nextStack();
				if (next == null) {
					pilot.boxes.close();
					enter(Step.TAKE);
					return;
				}
				boolean before = pilot.boxes.quick;
				pilot.boxes.quick |= only == null && !tunnel;
				pilot.boxes.click(next, 0, ContainerInput.QUICK_MOVE);
				pilot.boxes.quick = before;
				clicks++;
			}
		}
	}

	/** Ore and gems first, then the biggest stacks. */
	private Slot nextStack() {
		List<Slot> box = pilot.boxes.boxSlots();
		if (returning) {
			// All of it came out of this box, so most of it fits. What it climbs with goes too when the box would find no slot otherwise.
			return Boxes.find(pilot.boxes.bagSlots(), s -> (goes(s) || bag.full() && dug(s)) && pilot.boxes.roomFor(s));
		}
		Predicate<ItemStack> fits = stack -> goes(stack) && pilot.boxes.roomFor(stack)
				&& (enough(stack) || Boxes.find(box, s -> ItemStack.isSameItemSameComponents(s, stack)) != null);
		return pilot.boxes.bagSlots().stream().filter(s -> s.hasItem() && fits.test(s.getItem()))
				.min(Comparator.<Slot>comparingInt(s -> ore(s.getItem()) ? 0 : 1).thenComparingInt(s -> -s.getItem().getCount())).orElse(null);
	}

	private void take() {
		if (pilot.walker.active()) {
			pilot.walker.tick();
			return;
		}
		if (makeRoom()) {
			return;
		}
		if (!boxAt(spot)) {
			enter(Step.FETCH);
			return;
		}
		boolean dug = pilot.hands.dig(spot) != Hands.Result.FAILED;
		if (dug && ticks <= STEP_LIMIT) {
			return;
		}
		if (++walks <= WALKS) {
			ticks = 0;
			pilot.walker.start(PathSearch.see(terrain, spot, null, true), true, null);
			return;
		}
		pilot.say("I can't get at my shulker box at " + spot.toShortString() + " any more. It's still standing there.");
		done();
	}

	/** What it picked up meanwhile may have taken the slot the box came from. Returns true while it is busy with that. */
	private boolean makeRoom() {
		if (ticks > STEP_LIMIT || !bag.full()) {
			return false;
		}
		// Rather than the dirt it climbs with: those get picked up again.
		return only != null && bag.throwOut(bag.smallest(only), place.away()) || bag.clearSlot(place.away());
	}

	private void fetch() {
		if (bag.count(Packer::box) >= had) {
			if (refused && clicks == 0 && ++refusals <= REFUSALS) {
				refused = false;
				enter(Step.PLACE);
			} else {
				done();
			}
		} else if (makeRoom()) {
			Pilot.debug("making room for the box");
		} else if (boxAt(spot)) {
			// The server had not heard of it being mined.
			enter(Step.TAKE);
		} else if (task.collect(Packer::box, FETCH_RADIUS)) {
			ticks = 0;
		} else if (ticks == APPEARS / 2) {
			bag.resync();
		} else if (ticks > APPEARS) {
			pilot.say("My shulker box hasn't come back yet. It should be near " + spot.toShortString() + ", and I'll take it along when I see it.");
			missing = spot;
			complete = had;
			done();
		}
	}

	private void done() {
		standing = null;
		terrain.box = null;
		step = Step.NONE;
		store = null;
		failures = clicks == 0 ? failures + 1 : 0;
		if (clicks == 0) {
			later(tunnel || only != null ? RETRY_PLACE : RETRY);
		}
	}

	// ---- Where ----

	/** Beside a hole. */
	private boolean edge(BlockPos pos) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos beside = pos.relative(side);
			if (terrain.passable(beside) && !terrain.floor(beside.below())) {
				return true;
			}
		}
		return false;
	}

	/** Somewhere flat, so the box can't fall off anywhere when it is mined again. edges: beside a hole if need be. */
	private BlockPos find(boolean edges) {
		BlockPos feet = terrain.feet();
		BlockPos best = null;
		double bestScore = Double.MAX_VALUE;
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-REACH, -1, -REACH), feet.offset(REACH, 1, REACH))) {
			if (!fits(pos) || !edges && edge(pos)) {
				continue;
			}
			double score = Math.sqrt(pos.distSqr(feet));
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos beside = pos.relative(side);
				score += terrain.passable(beside) && !terrain.floor(beside.below()) ? 10 : 0;
			}
			if (score < bestScore) {
				bestScore = score;
				best = pos.immutable();
			}
		}
		return best;
	}

	private boolean fits(BlockPos pos) {
		if (terrain.digger != null && terrain.digger.pending(pos.below())) {
			// For the server it may be gone already, and the box would stand one block lower than it is looked for.
			return false;
		}
		return place.free(pos) && terrain.state(pos).isAir() && terrain.state(pos.above()).isAir() && (terrain.supports(pos.below()) || place.bears(pos.below())) && !boxAt(pos.below())
				&& !terrain.player.getBoundingBox().intersects(new AABB(pos)) && terrain.aimAt(pos.below(), Direction.UP) != null && dry(pos);
	}

	/** Nothing around that could wash the box away or burn it. */
	private boolean dry(BlockPos pos) {
		for (BlockPos near : BlockPos.betweenClosed(pos.offset(-2, -1, -2), pos.offset(2, 1, 2))) {
			if (terrain.liquid(near)) {
				return false;
			}
		}
		return true;
	}
}