package taskpilot;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.GlobalPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.entity.LidBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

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
	/** So long after it has looked into a chest itself, the lid may still be open from that. */
	private static final int OWN_LID = 100;
	private static final int WATCH_EVERY = 5;
	private static final int TRIES = 3;
	private static final int PUT_LIMIT = 200;
	/** So many places for a box that it can't get to, and it takes any that is in reach. */
	private static final int VAIN = 5;
	/** These do something when they are clicked. */
	private static final Set<String> TOUCHY = Set.of("loom", "note_block", "respawn_anchor", "target");
	/** Good for crafting, or for the next chest. */
	private static final Set<String> USEFUL = Set.of("stick", "crafting_table", "chest", "barrel", "iron_ingot", "wheat", "torch", "bucket", "water_bucket");

	/**
	 * What was in each chest when it was last looked into, with an empty stack for every free slot, and when that was. With dozens of
	 * chests it takes minutes to look again, so this outlives the job. It only says where to go first: what counts is what is there.
	 */
	private static final Map<GlobalPos, List<ItemStack>> SEEN = new HashMap<>();
	private static final Map<GlobalPos, Long> SEEN_AT = new HashMap<>();
	/** Somebody else opened these since it has looked. */
	private static final Set<GlobalPos> TOUCHED = new HashSet<>();
	private static WeakReference<Object> server = new WeakReference<>(null);
	private static int watched;

	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final Boxes boxes;
	private final Base base;
	private final AreaTask home;
	private final Packer packer;
	/** What the player had along at the start. Those kinds stay in the bag. */
	private final Set<String> own;
	/** When this visit began. */
	private long began;
	/** Those that didn't open this time. */
	private final Set<BlockPos> shut = new HashSet<>();
	/** It has tried those once more. */
	private boolean again;
	private BlockPos target;
	private int clicks;
	/** Places where a box or a chest did not work out. */
	private final Set<BlockPos> bad = new HashSet<>();
	private BlockPos heading;
	/** Would also put a box where it is in the way for a moment. */
	private boolean anywhere;
	private int vain;
	private int before = -1;
	private int tries;
	private boolean full;
	private boolean stranded;
	/** Where the next chest goes. */
	private BlockPos next;
	private int putTicks;
	private int puts;
	/** For the status: how many boxes had something in them, and the chest it looks into for room. */
	private int total;
	private String search = "";
	/** Chests it opened for room on this visit that had none. */
	private int misses;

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

	/** Every chest is full, and something is left that should go in. Not so when it couldn't get to most of them. */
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
		began = now();
		total = 0;
		misses = 0;
		shut.clear();
		again = false;
		bad.clear();
		anywhere = false;
		vain = 0;
		before = -1;
		tries = 0;
		puts = 0;
		full = false;
		stranded = false;
	}

	private long now() {
		return terrain.level.getGameTime();
	}

	long began() {
		return began;
	}

	private GlobalPos at(BlockPos chest) {
		return GlobalPos.of(terrain.level.dimension(), chest);
	}

	private static void forget(GlobalPos at) {
		SEEN.remove(at);
		SEEN_AT.remove(at);
	}

	/**
	 * Call every tick, also without a job. Whatever somebody opens may have other things in it afterwards, so it has to look there again.
	 * The game only tells of lids within 64 blocks.
	 */
	static void watch(Minecraft mc) {
		if (mc.getConnection() != server.get()) {
			left(mc, List.of());
		}
		boolean busy = mc.player == null || mc.level == null || Pilot.running() && mc.player.containerMenu != mc.player.inventoryMenu;
		if (busy || SEEN.isEmpty() || ++watched % WATCH_EVERY != 0) {
			return;
		}
		for (GlobalPos at : List.copyOf(SEEN.keySet())) {
			if (!at.dimension().equals(mc.level.dimension()) || !mc.level.isLoaded(at.pos())) {
				continue;
			}
			if (slots(mc.level.getBlockState(at.pos())) != SEEN.get(at).size()) {
				forget(at);
			} else if (mc.level.getGameTime() - SEEN_AT.get(at) > OWN_LID && open(mc.level, at.pos())) {
				Pilot.debug("somebody opened the chest at " + at.pos().toShortString());
				forget(at);
				TOUCHED.add(at);
			}
		}
	}

	private static boolean open(Level level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		return state.getBlock() instanceof BarrelBlock ? state.getValue(BarrelBlock.OPEN) : level.getBlockEntity(pos) instanceof LidBlockEntity lid && lid.getOpenNess(1) > 0;
	}

	/** How much goes into it, 0 when it is no chest. */
	private static int slots(BlockState state) {
		String id = Terrain.id(state);
		return !id.equals("chest") && !id.equals("barrel") ? 0 : state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE ? 54 : 27;
	}

	/** For another version of this mod. */
	static List<Object[]> left() {
		List<Object[]> all = new ArrayList<>();
		SEEN.forEach((at, inside) -> all.add(new Object[] {at, inside, SEEN_AT.get(at)}));
		return all;
	}

	/** Forgets what it knew and goes by this. */
	@SuppressWarnings("unchecked")
	static void left(Minecraft mc, List<?> all) {
		server = new WeakReference<>(mc.getConnection());
		SEEN.clear();
		SEEN_AT.clear();
		TOUCHED.clear();
		for (Object entry : all) {
			Object[] one = (Object[]) entry;
			SEEN.put((GlobalPos) one[0], (List<ItemStack>) one[1]);
			SEEN_AT.put((GlobalPos) one[0], (Long) one[2]);
		}
	}

	/** For the chest that is open now. */
	void look(BlockPos chest) {
		SEEN.put(at(chest), boxes.boxSlots().stream().map(s -> s.getItem().copy()).toList());
		SEEN_AT.put(at(chest), now());
		TOUCHED.remove(at(chest));
	}

	void shut(BlockPos chest) {
		shut.add(chest);
	}

	int closed() {
		return shut.size();
	}

	/** It has looked into it since then, and nobody else opened it afterwards. */
	boolean knows(BlockPos chest, long since) {
		return SEEN.containsKey(at(chest)) && SEEN_AT.get(at(chest)) >= since && SEEN.get(at(chest)).size() == slots(terrain.state(chest));
	}

	/** What it remembers to be in there, or null. */
	List<ItemStack> inside(BlockPos chest) {
		return knows(chest, Long.MIN_VALUE) ? SEEN.get(at(chest)) : null;
	}

	/** Those that open, the nearest first. */
	List<BlockPos> chests() {
		BlockPos feet = terrain.feet();
		return base.chests.stream().filter(chest -> !shut.contains(chest)).sorted(Comparator.comparingDouble(feet::distSqr)).toList();
	}

	/** Of these, the ones that it has not looked into since then: first where somebody else has been, then those it never saw, then the others. */
	List<BlockPos> unknown(List<BlockPos> chests, long since) {
		return chests.stream().filter(chest -> !knows(chest, since)).sorted(Comparator.comparingInt(chest -> TOUCHED.contains(at(chest)) ? 0 : inside(chest) == null ? 1 : 2)).toList();
	}

	/** How many of something are in all the chests together, as far as it knows. */
	int count(Predicate<ItemStack> wanted) {
		return base.chests.stream().map(this::inside).filter(java.util.Objects::nonNull).flatMap(List::stream).filter(s -> !s.isEmpty() && wanted.test(s)).mapToInt(ItemStack::getCount).sum();
	}

	private static boolean started(ItemStack there, ItemStack stack) {
		return ItemStack.isSameItemSameComponents(there, stack) && there.getCount() < there.getMaxStackSize();
	}

	static boolean fits(List<ItemStack> inside, ItemStack stack) {
		return inside.stream().anyMatch(there -> there.isEmpty() || started(there, stack));
	}

	/** How many of these stacks go into a chest like this. */
	private static int takes(List<ItemStack> inside, List<ItemStack> load) {
		long free = inside.stream().filter(ItemStack::isEmpty).count();
		int all = 0;
		for (ItemStack stack : load) {
			all += inside.stream().anyMatch(there -> started(there, stack)) || free-- > 0 ? 1 : 0;
		}
		return all;
	}

	/**
	 * Where to go with this: to the nearest chest that takes all of it as far as it remembers, or else to the one with free slots that
	 * takes the most. Going to every stack that is not full yet would be one more chest for each kind of ore.
	 */
	private BlockPos chestFor(List<ItemStack> load) {
		search = "";
		List<BlockPos> chests = chests();
		BlockPos roomy = null;
		BlockPos started = null;
		int most = 0;
		for (BlockPos chest : chests) {
			List<ItemStack> inside = inside(chest);
			int takes = inside == null ? 0 : takes(inside, load);
			if (takes == load.size()) {
				return chest;
			}
			if (takes > most && inside.stream().anyMatch(ItemStack::isEmpty)) {
				roomy = chest;
				most = takes;
			}
			started = started == null && takes > 0 ? chest : started;
		}
		if (roomy != null) {
			return roomy;
		}
		List<BlockPos> unknown = unknown(chests, Long.MIN_VALUE);
		if (unknown.isEmpty() && started != null) {
			return started;
		}
		boolean fresh = !unknown.isEmpty();
		// Somebody may have taken something out since.
		unknown = fresh ? unknown : unknown(chests, began);
		if (unknown.isEmpty()) {
			return null;
		}
		search = ", looking for room in chest " + (chests.size() - unknown(chests, began).size() + 1) + " of " + chests.size();
		// They fill up from the bed outwards, so after a full one it tries the far end.
		return fresh && misses % 2 == 1 ? base.chests.reversed().stream().filter(unknown::contains).findFirst().orElseThrow() : unknown.getFirst();
	}

	private boolean room() {
		return bag.count(Depot::chest) > 0 || chests().stream().anyMatch(chest -> !knows(chest, began) || inside(chest).stream().anyMatch(ItemStack::isEmpty));
	}

	private int loaded() {
		return bag.count(Packer::loaded) + (boxOut() ? 1 : 0);
	}

	/** Which box it is at, and whether it still has to find room. */
	String status() {
		return "Emptying the shulker boxes into the chests" + (total > 1 ? ", box " + Math.clamp(total - loaded() + 1, 1, total) + " of " + total : "") + search;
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
				misses += !search.isEmpty() && inside(target).stream().noneMatch(ItemStack::isEmpty) ? 1 : 0;
				search = "";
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
				forget(at(next.relative(side)));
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

	/** Call every tick. DONE: everything is in the chests. FAILED: something is left, see full and stranded. Neither: it doesn't get to the chests. */
	Hands.Result tick() {
		boxes.quick = true;
		total = Math.max(total, loaded());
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
				if (++vain >= VAIN && !anywhere) {
					anywhere = true;
					bad.clear();
				}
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
				if (again()) {
					return Hands.Result.BUSY;
				}
				full = mostSeen();
				return end(Hands.Result.FAILED);
			}
			default -> { }
		}
		before = bag.count(Packer::loaded);
		if (before == 0) {
			return end(Hands.Result.DONE);
		}
		if (packer.rejected() || !room()) {
			if (again()) {
				return Hands.Result.BUSY;
			}
			full = mostSeen();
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

	/** Chests that didn't open are not full. Its own box may have been in the way, and it has that back now. */
	private boolean again() {
		if (again || shut.isEmpty()) {
			return false;
		}
		Pilot.debug(shut.size() + " chests didn't open, trying them once more from " + terrain.feet());
		again = true;
		shut.clear();
		packer.drop();
		return true;
	}

	/** One that never opens doesn't matter, but from a place where it gets to hardly any it can't tell whether they are full. */
	private boolean mostSeen() {
		return shut.size() * 2 <= base.chests.size();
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
		search = "";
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
		return parts(pos) || onSteps(pos);
	}

	/** The only way up for somebody one step further down. */
	private boolean onSteps(BlockPos pos) {
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos low = pos.relative(side).below();
			if (!stands(low) || !walkable(low.above(2))) {
				continue;
			}
			boolean other = false;
			for (Direction way : Direction.Plane.HORIZONTAL) {
				BlockPos beside = low.relative(way);
				other |= !beside.above().equals(pos) && (stands(beside) || stands(beside.above()));
			}
			if (!other) {
				return true;
			}
		}
		return false;
	}

	private boolean stands(BlockPos pos) {
		return walkable(pos) && walkable(pos.above()) && terrain.floor(pos.below());
	}

	private boolean parts(BlockPos pos) {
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
