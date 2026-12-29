package taskpilot;

import java.util.List;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * A visit to the base: puts away what was mined, also what is in the shulker boxes (see Depot), takes food and tools, crafts
 * pickaxes and gathers wood and food when the chests have none. Diamonds are used up only when there is no good pickaxe left.
 */
final class Supplies {
	private static final int USES_LOW = 100;
	private static final int USES_WANTED = 2000;
	private static final int USES_TAKEN = 6000;
	/** Nothing to eat and this hungry, or this badly hurt with no way to heal. */
	private static final int STARVING = 6;
	private static final float HURT = 10;
	private static final int MAX_PICKAXES = 10;
	/** Diamond pickaxes for one trip. That many last for about 6,000 blocks. */
	private static final int DIAMOND_PICKAXES = 4;
	private static final int DIAMONDS_EACH = 3;
	private static final int STICKS_EACH = 2;
	/** A crafting table takes as much wood as this many sticks. */
	private static final int TABLE_STICKS = 8;
	private static final int FREE_SLOTS = 4;
	private static final int FOOD_LOW = 4;
	private static final int FOOD_GATHER = 12;
	private static final int FOOD_KEEP = 32;
	private static final int KEEP_LOGS = 16;
	private static final int KEEP_COAL = 16;
	private static final int KEEP_STONE = 16;
	private static final int WOOD_TRIP = 6;
	private static final int RETRY_TICKS = 6000;
	private static final int MAX_WAIT = 5;
	private static final int STEP_LIMIT = 1200;
	private static final int ERRAND_LIMIT = 4800;
	private static final int MAX_CLICKS = 150;
	/** Empty shulker boxes to take along, as long as this many slots stay free for digging. */
	private static final int BOXES = 10;
	private static final int BOXES_KEEP_FREE = 10;
	/** So many it takes even with a fuller bag, down to this many free slots. Without a box all stone is thrown away, and the bag stays full of the rest. */
	private static final int BOXES_NEEDED = 6;
	private static final int BOXES_LEAST_FREE = 5;

	private enum Step { GO, FURNACE, STORE, UNLOAD, GATHER, WOOD, TABLE, CRAFT, TIDY, FOOD, DONE }

	private final Pilot pilot;
	private final Terrain terrain;
	private final Bag bag;
	private final Boxes boxes;
	private final Crafter crafter;
	private final Trek trek;
	private final Base base;
	private final AreaTask home;
	private final Depot depot;
	/** It has shulker boxes along, and everything in them goes into the chests this time. */
	private boolean hauls;
	/** There was no place to put the boxes down, so the full ones go into the chests as they are. */
	private boolean whole;
	/** When it may go up to unload again after that didn't work. */
	private long unloadAt;
	/** A box that it could not get back. Not worth going up for again. */
	private BlockPos leftOut;
	private boolean saidChestsFull;
	private boolean saidMissing;
	private Step step;
	private int stepTicks;
	private int clicks;
	private int chest;
	private boolean needPickaxes;
	/** It has so few uses left that it makes some when the chests have none. */
	private boolean crafts;
	private int made;
	private int madeDiamond;
	private boolean emptiedMore;
	private Crafter.Recipe recipe;
	private BlockPos spot;
	private Task errand;
	private boolean gaveUp;
	private int errandTicks;
	private boolean triedWood;
	private boolean triedCrops;
	private boolean triedBread;
	private boolean triedHunt;
	private boolean saidFull;
	private long retryAt;
	private int failures;
	private int emptyHanded;
	private boolean wasLow;
	/** Went up for food since it last had any. */
	private boolean askedForFood;
	/** Only swaps shulker boxes at the chests this time. */
	private boolean onlyChests;

	Supplies(Pilot pilot, Base base, AreaTask home) {
		this.pilot = pilot;
		this.terrain = pilot.terrain;
		this.bag = pilot.bag;
		this.boxes = pilot.boxes;
		this.crafter = new Crafter(pilot.terrain.player, pilot.boxes);
		this.trek = new Trek(pilot.terrain, pilot.walker);
		this.base = base;
		this.home = home;
		this.depot = new Depot(pilot, base, home);
	}

	private long now() {
		return terrain.level.getGameTime();
	}

	/** The pickaxes are nearly used up, or everything it can carry is full. Nothing else is worth the way up, except not starving. */
	boolean needed() {
		// No waiting when the last visit went fine and it has run out since.
		boolean ranOut = low() && !wasLow && failures == 0;
		return ((now() >= retryAt || ranOut) && low()) || wantsMeal() || unloadDue();
	}

	/** Its boxes and the bag are full, or one of the boxes is still standing up there. */
	boolean unloadDue() {
		return home.laden() && unloads() || depot.boxOut() && now() >= unloadAt && !Packer.standing().equals(leftOut);
	}

	/** There are chests to put things into. */
	boolean unloads() {
		return Packer.on() && now() >= unloadAt && (!base.chests.isEmpty() || bag.count(Depot::chest) > 0);
	}

	/** The chests are full, and so is everything it carries. */
	boolean stuck() {
		return depot.full() && bag.count(Packer::full) > 0 && (bag.count(Packer::usable) == 0 || home.laden());
	}

	/** Full boxes from a job that was stopped. */
	boolean leftovers() {
		return unloads() && !emptied();
	}

	boolean emptied() {
		return !depot.boxOut() && bag.count(Packer::loaded) == 0;
	}

	/** For the end of the job: what could not be put away, or nothing. A box that still stands somewhere is named by Pilot. */
	String rest() {
		int boxes = Packer.on() && home.hasBoxes() && !base.chests.isEmpty() ? bag.count(Packer::loaded) : 0;
		return boxes == 0 ? "" : (boxes == 1 ? " One shulker box is still full" : " " + boxes + " shulker boxes are still full")
						+ (depot.full() ? ", because all the chests are full. Put more chests within 8 blocks of the bed and start again to empty " : ". Start again to empty ")
						+ (boxes == 1 ? "it." : "them.");
	}

	static String fullText() {
		return "All the chests at the top are full, and so are my shulker boxes, so I stopped. I threw nothing away. Put more chests within 8 blocks of the bed, or give me some to put down, and start again.";
	}

	/** The way up may have to be dug first. */
	private boolean low() {
		return bag.pickaxeUses() < USES_LOW + home.reserve();
	}

	/** Only once until it has had food again, because the chests may well be empty. */
	private boolean wantsMeal() {
		if (bag.hasMeal()) {
			askedForFood = false;
			return false;
		}
		int level = terrain.player.getFoodData().getFoodLevel();
		return !askedForFood && (level <= STARVING || (level < Pilot.HEALS_FROM && terrain.player.getHealth() <= HURT));
	}

	/** The way up is open again, so there is no need to wait. */
	void tryAgain() {
		if (failures > 0) {
			failures = 0;
			retryAt = 0;
			unloadAt = 0;
			askedForFood = false;
		}
	}

	boolean carriesTreasure() {
		return !base.chests.isEmpty() && bag.count(s -> Bag.treasure(s) || Packer.full(s)) > 0
				|| unloads() && (depot.boxOut() || bag.count(Packer::loaded) > 0 || home.hasBoxes() && bag.count(depot::goes) > 0);
	}

	/** Makes the next visit a short one. Always true. */
	boolean onlyChests() {
		onlyChests = true;
		return true;
	}

	String status() {
		return errand != null ? errand.status() : step == Step.UNLOAD ? "Emptying the shulker boxes into the chests" : "At the base";
	}

	/** Leaves it for a while, and for longer each time the base can't be reached. */
	void putOff() {
		cancel();
		askedForFood = true;
		failures++;
		retryAt = now() + (long) RETRY_TICKS * failures;
		unloadAt = retryAt;
	}

	void cancel() {
		boxes.close();
		depot.cancel();
		trek.cancel();
		endErrand();
		step = null;
		onlyChests = false;
	}

	/** Call every tick. Returns true once the visit is over. */
	boolean tick() {
		if (step == null) {
			begin();
		}
		if (errand != null) {
			runErrand();
			return false;
		}
		if (gaveUp) {
			putOff();
			return true;
		}
		if (++stepTicks > STEP_LIMIT) {
			Pilot.debug("supply step " + step + " took too long");
			next(step == Step.DONE ? Step.DONE : Step.values()[step.ordinal() + 1]);
		}
		switch (step) {
			case GO -> go();
			case FURNACE -> furnace();
			case STORE -> store();
			case UNLOAD -> unload();
			case GATHER -> gather();
			case WOOD -> wood();
			case TABLE -> table();
			case CRAFT -> craft();
			case TIDY -> tidy();
			case FOOD -> food();
			case DONE -> {
				Pilot.debug("supplies done: pickaxe uses " + bag.pickaxeUses() + ", food " + bag.count(Bag::food) + ", empty boxes " + bag.count(Packer::usable));
				if (onlyChests) {
					cancel();
					return true;
				}
				cancel();
				failures = 0;
				leftOut = depot.boxOut() ? Packer.standing() : null;
				if (unloadDue() && !stuck()) {
					Pilot.debug("still laden after a visit");
					unloadAt = now() + RETRY_TICKS;
				}
				// No use coming back every few minutes when there was nothing to get.
				wasLow = low();
				emptyHanded = wasLow ? Math.min(emptyHanded + 1, MAX_WAIT) : 0;
				retryAt = now() + (long) RETRY_TICKS * (1 + emptyHanded);
				return true;
			}
		}
		return false;
	}

	private void begin() {
		next(Step.GO);
		askedForFood = true;
		gaveUp = false;
		depot.begin();
		whole = false;
		emptiedMore = false;
		hauls = unloads() && (home.hasBoxes() || depot.boxOut());
		crafts = !home.emptying() && bag.pickaxeUses() < USES_WANTED / 2;
		// The next load is a big one, so it takes enough along for that.
		needPickaxes = crafts || hauls && home.goesOn() && bag.pickaxeUses() < USES_TAKEN / 2;
		made = 0;
		madeDiamond = 0;
		triedWood = false;
		triedCrops = false;
		triedBread = false;
		triedHunt = false;
	}

	private void next(Step to) {
		Pilot.debug("supply step " + to + ", logs " + bag.count(Crafter::log) + ", food " + bag.count(Bag::food) + ", stone " + bag.count(s -> s.is(ItemTags.STONE_TOOL_MATERIALS)));
		boxes.tidy();
		boxes.close();
		depot.cancel();
		pilot.walker.cancel();
		step = to;
		stepTicks = 0;
		clicks = 0;
		chest = 0;
		recipe = null;
		spot = null;
	}

	private void go() {
		if (!trek.active()) {
			if (PathSearch.flat(terrain.feet(), base.middle) <= 4 && Math.abs(terrain.feet().getY() - base.middle.getY()) <= 3) {
				base.scan();
				next(Step.FURNACE);
				return;
			}
			trek.start(PathSearch.within(p -> PathSearch.flat(p, base.middle) <= 4 && Math.abs(p.getY() - base.middle.getY()) <= 3, base.middle),
					base.middle, false, true);
		}
		if (trek.tick() == Hands.Result.FAILED) {
			if (failures == 0) {
				pilot.say("I couldn't get to the base. I'll try again later.");
			}
			gaveUp = true;
			return;
		}
		// Walking a long way is not being stuck.
		stepTicks = 0;
	}

	// ---- Furnace: iron for pickaxes, or meat. It works while the player is away, and the next visit empties it. ----

	private static boolean meat(ItemStack stack) {
		return java.util.Set.of("beef", "porkchop", "mutton", "chicken", "rabbit", "cod", "salmon").contains(Bag.id(stack));
	}

	/** Never puts the last food in, because cooking takes a while. */
	private boolean spareMeat(ItemStack stack) {
		return meat(stack) && bag.count(Bag::food) - (Bag.food(stack) ? stack.getCount() : 0) >= FOOD_LOW;
	}

	private void furnace() {
		if (base.furnace == null || onlyChests || clicks > 12) {
			next(Step.STORE);
			return;
		}
		switch (boxes.open(base.furnace)) {
			case FAILED -> next(Step.STORE);
			case BUSY -> { }
			case DONE -> {
				if (!boxes.ready()) {
					return;
				}
				clicks++;
				List<Slot> box = boxes.boxSlots();
				List<Slot> mine = boxes.bagSlots();
				if (box.size() < 3) {
					next(Step.STORE);
				} else if (box.get(2).hasItem() && !bag.full()) {
					boxes.click(box.get(2), 0, ContainerInput.QUICK_MOVE);
				} else if (!box.get(1).hasItem() && Boxes.find(mine, s -> s.is(ItemTags.COALS)) == null) {
					next(Step.STORE);
				} else if (!box.get(0).hasItem() && Boxes.find(mine, this::spareMeat) != null) {
					boxes.click(Boxes.find(mine, this::spareMeat), 0, ContainerInput.QUICK_MOVE);
				} else if (!box.get(0).hasItem() && Boxes.find(mine, s -> Bag.id(s).equals("raw_iron")) != null) {
					boxes.click(Boxes.find(mine, s -> Bag.id(s).equals("raw_iron")), 0, ContainerInput.QUICK_MOVE);
				} else if (box.get(0).hasItem() && !box.get(1).hasItem() && Boxes.find(mine, s -> s.is(ItemTags.COALS)) != null) {
					boxes.click(Boxes.find(mine, s -> s.is(ItemTags.COALS)), 0, ContainerInput.QUICK_MOVE);
				} else {
					next(Step.STORE);
				}
			}
		}
	}

	// ---- Chests ----

	private void store() {
		while (chest < base.chests.size() && dull(base.chests.get(chest))) {
			chest++;
		}
		if (chest >= base.chests.size()) {
			if (!hauls && !base.chests.isEmpty() && carriesTreasure() && Boxes.find(boxes.bagSlots(), this::putAway) != null && !saidFull) {
				saidFull = true;
				pilot.say("The chests by the bed are full, so I'm still carrying some of what I mined.");
			}
			next(onlyChests ? Step.DONE : whole ? Step.GATHER : Step.UNLOAD);
			return;
		}
		BlockPos at = base.chests.get(chest);
		boxes.quick = hauls;
		switch (boxes.open(at)) {
			case FAILED -> {
				depot.shut(at);
				nextChest();
			}
			case BUSY -> { }
			case DONE -> {
				if (!boxes.ready()) {
					return;
				}
				Slot out = clicks < MAX_CLICKS ? Boxes.find(boxes.bagSlots(), s -> putAway(s) && boxes.roomFor(s)) : null;
				if (out != null) {
					boxes.click(out, 0, ContainerInput.QUICK_MOVE);
					clicks++;
					return;
				}
				List<ItemStack> inside = boxes.boxSlots().stream().map(Slot::getItem).toList();
				Slot in = clicks < MAX_CLICKS && !bag.full() ? Boxes.find(boxes.boxSlots(), s -> take(s, inside)) : null;
				if (in != null) {
					boxes.click(in, 0, ContainerInput.QUICK_MOVE);
					clicks++;
					return;
				}
				if (clicks < MAX_CLICKS && trade()) {
					clicks++;
					return;
				}
				depot.look(at);
				nextChest();
			}
		}
	}

	/** Nothing to put into this chest or to take out of it, as far as it remembers. With many full chests that saves most of the time. */
	private boolean dull(BlockPos at) {
		List<ItemStack> inside = !hauls || wantsMore() || bag.count(Bag::food) < FOOD_LOW ? null : depot.inside(at);
		return inside != null && inside.stream().noneMatch(s -> !s.isEmpty() && take(s, inside))
				&& boxes.bagSlots().stream().noneMatch(s -> s.hasItem() && putAway(s.getItem()) && Depot.fits(inside, s.getItem()));
	}

	/** Everything out of the shulker boxes, and the boxes come along again. */
	private void unload() {
		if (!hauls) {
			next(Step.GATHER);
			return;
		}
		// It has limits of its own.
		stepTicks = 0;
		switch (depot.tick()) {
			case BUSY -> { }
			case DONE -> next(Step.GATHER);
			case FAILED -> {
				if (depot.stranded()) {
					Pilot.debug("the boxes go into the chests as they are");
					whole = true;
					next(Step.STORE);
					return;
				}
				if (!saidChestsFull && !stuck() && home.goesOn()) {
					saidChestsFull = true;
					pilot.say("The chests at the top are full. I'll go on until my shulker boxes are full too, and then stop. Put more chests within 8 blocks of the bed.");
				}
				next(Step.GATHER);
			}
		}
	}

	// ---- What it needs to make diamond pickaxes ----

	private static boolean diamond(ItemStack stack) {
		return Bag.id(stack).equals("diamond");
	}

	/** There is no pickaxe left that is worth anything, neither in the bag nor in a chest. */
	private boolean out() {
		return crafts && bag.pickaxeUses() < USES_WANTED / 2;
	}

	private int diamondPickaxesPossible() {
		return Math.min(DIAMOND_PICKAXES, (bag.count(Supplies::diamond) + depot.count(Supplies::diamond)) / DIAMONDS_EACH);
	}

	private int woodWanted() {
		return STICKS_EACH * diamondPickaxesPossible() + (base.table == null && bag.count(Supplies::table) == 0 ? TABLE_STICKS : 0);
	}

	private static boolean table(ItemStack stack) {
		return Bag.id(stack).equals("crafting_table");
	}

	private boolean wanted(ItemStack stack, List<ItemStack> inside) {
		if (stack.isEmpty()) {
			return false;
		}
		if (out() && diamondPickaxesPossible() > 0) {
			if (diamond(stack)) {
				return bag.count(Supplies::diamond) < DIAMONDS_EACH * diamondPickaxesPossible();
			}
			if (Bag.id(stack).equals("stick") || Crafter.plank(stack) || Crafter.log(stack)) {
				return sticksPossible() < woodWanted();
			}
			if (table(stack)) {
				return base.table == null && bag.count(Supplies::table) == 0;
			}
		}
		// There may have been no room for it before.
		return take(stack, inside);
	}

	/** A box in the chest, from an earlier job, that has diamonds in it. */
	private boolean treasureChest(ItemStack stack) {
		return out() && !emptiedMore && unloads() && diamondPickaxesPossible() == 0 && Packer.loaded(stack) && Packer.inside(stack, Supplies::diamond) >= DIAMONDS_EACH;
	}

	/** Goes back to the chests that have what is still missing. */
	private void gather() {
		List<ItemStack> known = chest < base.chests.size() ? depot.inside(base.chests.get(chest)) : null;
		if (chest >= base.chests.size()) {
			if (!emptiedMore && bag.count(s -> Packer.loaded(s) && Packer.inside(s, Supplies::diamond) >= DIAMONDS_EACH) > 0 && out() && diamondPickaxesPossible() == 0) {
				emptiedMore = true;
				hauls = true;
				next(Step.UNLOAD);
				return;
			}
			next(Step.WOOD);
			return;
		}
		if (known == null || bag.full() || known.stream().noneMatch(s -> wanted(s, known) || treasureChest(s) && bag.count(Packer::loaded) == 0)) {
			nextChest();
			return;
		}
		BlockPos at = base.chests.get(chest);
		switch (boxes.open(at)) {
			case FAILED -> nextChest();
			case BUSY -> { }
			case DONE -> {
				if (!boxes.ready()) {
					return;
				}
				List<ItemStack> inside = boxes.boxSlots().stream().map(Slot::getItem).toList();
				Slot in = clicks < MAX_CLICKS && !bag.full() ? Boxes.find(boxes.boxSlots(), s -> wanted(s, inside) || treasureChest(s) && bag.count(Packer::loaded) == 0) : null;
				if (in != null) {
					boxes.click(in, 0, ContainerInput.QUICK_MOVE);
					clicks++;
					return;
				}
				depot.look(at);
				nextChest();
			}
		}
	}

	/** Diamonds that are left over go back into a chest. */
	private void tidy() {
		if (depot.stow(Supplies::diamond) != Hands.Result.BUSY) {
			sayMissing();
			next(Step.FOOD);
		}
	}

	private void sayMissing() {
		if (!out()) {
			saidMissing = false;
			return;
		}
		if (saidMissing || bag.pickaxeUses() >= USES_LOW + home.reserve()) {
			return;
		}
		saidMissing = true;
		java.util.List<String> missing = new java.util.ArrayList<>();
		if (diamondPickaxesPossible() == 0) {
			missing.add("3 diamonds");
		}
		if (sticksPossible() < STICKS_EACH + (base.table == null ? TABLE_STICKS : 0) && depot.count(s -> Bag.id(s).equals("stick") || Crafter.plank(s) || Crafter.log(s)) == 0) {
			missing.add(base.table == null ? "wood for sticks and a crafting table (2 logs)" : "wood for sticks (1 log)");
		}
		pilot.say("I'm nearly out of pickaxes and there are none in the chests. " + (missing.isEmpty() ? "I couldn't make a diamond one."
				: "To make a diamond one I'm missing " + String.join(" and ", missing) + ".") + " Put that or pickaxes into a chest by the bed.");
	}

	/**
	 * With no slot free on either side, it throws out some stone to get at a pickaxe, or else swaps something it would
	 * put away for one. The swap needs that to be in the hotbar first.
	 */
	private boolean trade() {
		Slot pickaxe = !onlyChests && bag.full() && wantsMore() ? Boxes.find(boxes.boxSlots(), Bag::usablePickaxe) : null;
		if (pickaxe == null) {
			return false;
		}
		Slot stone = hauls ? null : Boxes.find(boxes.bagSlots(), bag::spare);
		if (stone != null) {
			boxes.click(stone, 1, ContainerInput.THROW);
			return true;
		}
		List<Slot> hotbar = boxes.bagSlots().stream().filter(s -> Inventory.isHotbarSlot(s.getContainerSlot())).toList();
		Slot ready = Boxes.find(hotbar, this::putAway);
		if (ready != null) {
			boxes.click(pickaxe, ready.getContainerSlot(), ContainerInput.SWAP);
			return true;
		}
		Slot give = Boxes.find(boxes.bagSlots(), this::putAway);
		if (give == null) {
			return false;
		}
		boxes.click(give, Inventory.getSelectionSize() - 1, ContainerInput.SWAP);
		return true;
	}

	private boolean wantsMore() {
		return needPickaxes && bag.pickaxeUses() < USES_TAKEN;
	}

	private void nextChest() {
		boxes.close();
		chest++;
		clicks = 0;
		stepTicks = 0;
	}


	private boolean putAway(ItemStack stack) {
		String id = Bag.id(stack);
		if (onlyChests || Packer.box(stack)) {
			return Packer.full(stack) && (whole || !hauls);
		}
		if (hauls && depot.goes(stack)) {
			return !(id.equals("iron_ingot") && crafts);
		}
		if (Bag.food(stack)) {
			return bag.count(Bag::food) - stack.getCount() >= FOOD_KEEP;
		}
		if (stack.is(ItemTags.LOGS)) {
			return bag.count(Crafter::log) - stack.getCount() >= KEEP_LOGS;
		}
		if (id.equals("iron_ingot")) {
			return !crafts;
		}
		if (id.equals("coal") && base.furnace != null) {
			return bag.count(s -> Bag.id(s).equals("coal")) - stack.getCount() >= KEEP_COAL;
		}
		return Bag.treasure(stack) || Bag.wornPickaxe(stack);
	}

	/** inside: what else is in that chest. */
	private boolean take(ItemStack stack, List<ItemStack> inside) {
		if (Packer.box(stack)) {
			boolean pickaxesFirst = !onlyChests && wantsMore() && inside.stream().anyMatch(Bag::usablePickaxe);
			// Those that are full now come along again empty.
			int have = bag.count(s -> Packer.usable(s) || hauls && !whole && Packer.full(s));
			return Packer.on() && Packer.empty(stack) && !pickaxesFirst && have < BOXES && bag.freeSlots() > (have < BOXES_NEEDED ? BOXES_LEAST_FREE : BOXES_KEEP_FREE);
		}
		if (onlyChests) {
			return false;
		}
		if (Bag.food(stack)) {
			return bag.count(Bag::food) < FOOD_KEEP;
		}
		if (Bag.id(stack).equals("wheat")) {
			return bag.count(Bag::food) < FOOD_GATHER && bag.count(s -> Bag.id(s).equals("wheat")) < 3;
		}
		if (Bag.usablePickaxe(stack)) {
			return wantsMore();
		}
		// Food and pickaxes go first. The rest only when there is room to spare.
		if (bag.freeSlots() < FREE_SLOTS) {
			return false;
		}
		if (!crafts || bag.pickaxeUses() >= USES_WANTED) {
			return false;
		}
		if (Bag.id(stack).equals("iron_ingot")) {
			return bag.count(s -> Bag.id(s).equals("iron_ingot")) < 3 * MAX_PICKAXES;
		}
		boolean wood = Bag.id(stack).equals("stick") || Crafter.plank(stack) || Crafter.log(stack);
		return wood && sticksPossible() < 2 * MAX_PICKAXES + 8;
	}

	// ---- Wood, crafting table, crafting ----

	private int sticksPossible() {
		return bag.count(s -> Bag.id(s).equals("stick")) + 2 * bag.count(Crafter::plank) + 8 * bag.count(Crafter::log);
	}

	private boolean wantsPickaxe() {
		return crafts && bag.freeSlots() > 1 && (wantsDiamond() || madeDiamond == 0 && made < MAX_PICKAXES && bag.pickaxeUses() < USES_WANTED && (iron() || stone()));
	}

	/** Enough for one long trip, so it doesn't use up all the diamonds at once. */
	private boolean wantsDiamond() {
		return madeDiamond < DIAMOND_PICKAXES && bag.count(Supplies::diamond) >= DIAMONDS_EACH && (madeDiamond > 0 || out());
	}

	private boolean iron() {
		return bag.count(s -> Bag.id(s).equals("iron_ingot")) >= 3;
	}

	private boolean stone() {
		return bag.count(s -> s.is(ItemTags.STONE_TOOL_MATERIALS)) >= KEEP_STONE;
	}

	private boolean wantsBread() {
		return bag.count(Bag::food) < FOOD_KEEP && bag.count(s -> Bag.id(s).equals("wheat")) >= 3;
	}

	/** Trips away from the base wait for daylight unless there is nothing left at all. */
	private boolean mayGoOut(boolean urgent) {
		return urgent || terrain.level.isBrightOutside();
	}

	private void wood() {
		if (crafts && !hauls && made == 0 && bag.pickaxeUses() < USES_WANTED && bag.makeRoom(terrain.player.getYRot(), FREE_SLOTS)) {
			return;
		}
		int forTable = base.table == null && bag.count(s -> Bag.id(s).equals("crafting_table")) == 0 ? 8 : 0;
		if (wantsPickaxe() && sticksPossible() < forTable + 2 && !triedWood && mayGoOut(bag.pickaxeUses() < USES_LOW)) {
			triedWood = true;
			start(new WoodTask(pilot, WOOD_TRIP, false));
			return;
		}
		next(Step.TABLE);
	}

	private void table() {
		// In the middle of a recipe some of the wood is on the cursor or in the grid, so it would look like too little.
		if (recipe == null && !wantsBread() && !(wantsPickaxe() && sticksPossible() >= 2)) {
			Pilot.debug("nothing to craft: short of pickaxes " + crafts + ", made " + made + ", free slots " + bag.freeSlots() + ", iron " + iron()
					+ ", diamonds " + bag.count(Supplies::diamond) + ", stone " + bag.count(s -> s.is(ItemTags.STONE_TOOL_MATERIALS)) + ", sticks possible " + sticksPossible());
			next(Step.TIDY);
			return;
		}
		if (base.table != null) {
			next(Step.CRAFT);
			return;
		}
		if (spot != null && Terrain.id(terrain.state(spot)).equals("crafting_table")) {
			base.table = spot;
			next(Step.CRAFT);
			return;
		}
		if (bag.count(s -> Bag.id(s).equals("crafting_table")) == 0 && recipe == null) {
			recipe = bag.count(Crafter::plank) >= 4 ? Crafter.TABLE : bag.count(Crafter::log) > 0 ? Crafter.PLANKS : null;
			if (recipe == null) {
				next(Step.TIDY);
				return;
			}
		}
		if (recipe != null) {
			switch (crafter.tick(recipe)) {
				case DONE -> recipe = null;
				case FAILED -> next(Step.TIDY);
				default -> { }
			}
			return;
		}
		if (spot == null || pilot.hands.fillSide(spot) == null) {
			spot = tableSpot();
			if (spot == null) {
				next(Step.TIDY);
				return;
			}
		}
		pilot.hands.fill(spot, s -> Bag.id(s).equals("crafting_table"));
	}

	private BlockPos tableSpot() {
		BlockPos feet = terrain.feet();
		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-2, -1, -2), feet.offset(2, 1, 2))) {
			boolean overFeet = pos.getX() == feet.getX() && pos.getZ() == feet.getZ();
			if (!overFeet && !home.area.contains(pos) && terrain.state(pos).isAir() && terrain.state(pos.above()).isAir()
					&& terrain.supports(pos.below()) && pilot.hands.fillSide(pos) != null) {
				return pos.immutable();
			}
		}
		return null;
	}

	private void craft() {
		if (base.table == null) {
			next(Step.TIDY);
			return;
		}
		if (recipe == null) {
			recipe = nextRecipe();
			if (recipe == null) {
				next(Step.TIDY);
				return;
			}
		}
		switch (boxes.open(base.table)) {
			case FAILED -> next(Step.TIDY);
			case BUSY -> { }
			case DONE -> {
				switch (crafter.tick(recipe)) {
					case DONE -> {
						if (recipe == Crafter.STONE_PICKAXE || recipe == Crafter.IRON_PICKAXE) {
							made++;
						}
						if (recipe == Crafter.DIAMOND_PICKAXE) {
							madeDiamond++;
							Pilot.debug("made a diamond pickaxe");
						}
						recipe = null;
						stepTicks = 0;
					}
					case FAILED -> next(Step.TIDY);
					default -> { }
				}
			}
		}
	}

	private Crafter.Recipe nextRecipe() {
		if (wantsBread()) {
			return Crafter.BREAD;
		}
		if (!wantsPickaxe()) {
			return null;
		}
		if (bag.count(s -> Bag.id(s).equals("stick")) < 2) {
			return bag.count(Crafter::plank) >= 2 ? Crafter.STICKS : bag.count(Crafter::log) > 0 ? Crafter.PLANKS : null;
		}
		return wantsDiamond() ? Crafter.DIAMOND_PICKAXE : iron() ? Crafter.IRON_PICKAXE : Crafter.STONE_PICKAXE;
	}

	// ---- Food ----

	private void food() {
		int have = bag.count(Bag::food);
		if (home.emptying() || have >= FOOD_GATHER || !mayGoOut(have == 0 && terrain.player.getFoodData().getFoodLevel() < 10)) {
			next(Step.DONE);
		} else if (!triedCrops) {
			triedCrops = true;
			start(new HarvestTask(pilot));
		} else if (!triedBread) {
			triedBread = true;
			next(wantsBread() ? Step.TABLE : Step.FOOD);
		} else if (!triedHunt) {
			triedHunt = true;
			start(new HuntTask(pilot, FOOD_GATHER));
		} else {
			if (have == 0) {
				pilot.say("I couldn't find any food. Put some in the chest by the bed. I'll go on until my health is down to half.");
			}
			next(Step.DONE);
		}
	}

	// ---- Trips ----

	private void start(Task trip) {
		Pilot.debug("errand " + trip.getClass().getSimpleName());
		boxes.close();
		pilot.walker.cancel();
		errand = trip;
		errandTicks = 0;
		terrain.use(new Terrain.Rules(trip.breakable(), home::keep, p -> !home.inPit(p), Terrain.SAFE_DROP));
	}

	/** Afterwards it goes back to the base, to put away what it got and see what is still missing. */
	private void runErrand() {
		errand.tick();
		if (errand.result() != null || ++errandTicks > ERRAND_LIMIT) {
			Pilot.debug("errand over: " + errand.result());
			endErrand();
			next(Step.GO);
		}
	}

	private void endErrand() {
		if (errand != null) {
			pilot.walker.cancel();
			errand = null;
			terrain.use(home.trip());
		}
	}
}
