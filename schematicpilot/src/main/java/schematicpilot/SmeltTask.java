package schematicpilot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

/** Smelts items in furnaces it puts down itself. It waits for what is needed right away and leaves the rest burning for later. */
final class SmeltTask extends Task {
	static final int MAX_FURNACES = 16;
	/** So many it makes when nobody has worked out how much time there is. */
	static final int USUAL = 8;
	/** How many items one piece of fuel smelts. */
	static final Map<String, Double> FUELS = new LinkedHashMap<>();
	private static final int SMELT_TICKS = 200;
	private static final int STACK = 64;
	/** So many for each furnace that is there anyway. More of them burn more coal, but it takes less time. */
	private static final int SHARE = 4;
	/** So many for another furnace to be worth its eight cobblestone. */
	private static final int WORTH = 8;
	private static final int MARGIN = 10;
	private static final double NEAR = 24;

	static {
		FUELS.put("coal", 8.0);
		FUELS.put("charcoal", 8.0);
		for (String wood : new String[] {"oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "pale_oak", "mangrove", "cherry", "poplar"}) {
			FUELS.put(wood + "_planks", 1.5);
		}
	}

	/** What is in a furnace nobody stands at. count: smelted or not. covered: for how many the fuel lasts. since: the game time it began. */
	record Load(Item result, int count, int covered, long since) {
		int done(long now) {
			return Math.clamp((now - since - MARGIN) / SMELT_TICKS, 0, Math.min(count, covered));
		}

		boolean over(long now) {
			return done(now) >= Math.min(count, covered);
		}
	}

	private static final class Oven {
		Station station;
		Load load;

		Oven(Station station, Load load) {
			this.station = station;
			this.load = load;
		}
	}

	/** Null when it only fetches what was left burning. */
	private final Item input;
	private final Item result;
	private final Slots slots;
	private final List<Oven> ovens = new ArrayList<>();
	private final int before;
	/** How many of an item are needed for something else, and must not be burnt. */
	private final java.util.function.ToIntFunction<Item> keep;
	/** How many it does not leave without. */
	private int now;
	/** How long to wait for all of those. After that it makes do with what is ready. */
	private final int patience;
	private int waited;
	private int left;
	private boolean begun;
	private Oven current;
	private boolean emptied;
	private int unseen;
	private String trouble;
	/** At most so many furnaces, because others are meant for something else. */
	private int most = MAX_FURNACES;
	/** Something is burning, so it was no failure although nothing has come out yet. */
	private boolean lit;

	SmeltTask(Pilot pilot, Supply.Batch batch, java.util.function.ToIntFunction<Item> keep, int now, int patience) {
		this(pilot, batch.options().getFirst(), batch.recipe().result(), keep, batch.times(), Math.min(now, batch.times()), patience);
	}

	/** Fills so many furnaces and leaves at once. */
	static SmeltTask light(Pilot pilot, Supply.Batch batch, java.util.function.ToIntFunction<Item> keep, int furnaces) {
		SmeltTask task = new SmeltTask(pilot, batch, keep, 0, 0);
		task.most = furnaces;
		return task;
	}

	boolean lit() {
		return lit;
	}

	private SmeltTask(Pilot pilot, Item input, Item result, java.util.function.ToIntFunction<Item> keep, int left, int now, int patience) {
		super(pilot);
		this.input = input;
		this.result = result;
		this.keep = keep;
		this.left = left;
		this.now = now;
		this.patience = patience;
		this.slots = new Slots(pilot.mc);
		this.before = bag.count(s -> s.is(result));
	}

	/** Gets things out of the furnaces that were left burning. */
	static SmeltTask collect(Pilot pilot, Item item, java.util.function.ToIntFunction<Item> keep, int amount, int patience) {
		BlockPos nearest = nearest(pilot, item);
		List<BlockPos> close = lit(pilot, item).stream().filter(p -> p.distSqr(nearest) <= NEAR * NEAR).toList();
		int there = close.stream().mapToInt(p -> pilot.burning.get(p).count()).sum();
		SmeltTask task = new SmeltTask(pilot, null, item, keep, 0, Math.min(amount, there), patience);
		close.forEach(p -> task.ovens.add(new Oven(new Station(pilot, p), pilot.burning.get(p))));
		return task;
	}

	private static List<BlockPos> lit(Pilot pilot, Item item) {
		return pilot.burning.entrySet().stream().filter(e -> e.getValue().result() == item && !pilot.unusable.contains(e.getKey())).map(Map.Entry::getKey).toList();
	}

	/** How much of an item will come out of the furnaces that are burning. */
	static int burning(Pilot pilot, Item item) {
		return lit(pilot, item).stream().mapToInt(p -> pilot.burning.get(p).count()).sum();
	}

	/** How much of an item is done and only has to be taken out. */
	static int ready(Pilot pilot, Item item) {
		long time = pilot.terrain.level.getGameTime();
		return lit(pilot, item).stream().mapToInt(p -> pilot.burning.get(p).done(time)).sum();
	}

	/** Ticks until so many of an item are done, or 0 when they are. */
	static int until(Pilot pilot, Item item, int amount) {
		long time = pilot.terrain.level.getGameTime();
		List<Load> loads = lit(pilot, item).stream().map(pilot.burning::get).toList();
		for (int ticks = 0; ticks < STACK * SMELT_TICKS; ticks += SMELT_TICKS / 4) {
			long then = time + ticks;
			if (loads.stream().mapToInt(load -> load.done(then)).sum() >= amount) {
				return ticks;
			}
		}
		return STACK * SMELT_TICKS;
	}

	static BlockPos nearest(Pilot pilot, Item item) {
		return lit(pilot, item).stream().min(java.util.Comparator.comparingDouble(p -> p.distSqr(pilot.terrain.feet()))).orElseThrow();
	}

	/** Furnaces that are carried or that this build put down earlier somewhere close by, and that are free. */
	static int available(Pilot pilot) {
		return pilot.bag.count(s -> s.is(Items.FURNACE)) + (int) pilot.terrain.placed.stream().filter(p -> pilot.terrain.state(p).is(Blocks.FURNACE)
				&& !pilot.unusable.contains(p) && !pilot.burning.containsKey(p) && Station.near(pilot.terrain.feet(), p)).count();
	}

	/** How many furnaces so many items are worth making. */
	static int worth(int items) {
		return Math.clamp((items + WORTH - 1) / WORTH, 1, MAX_FURNACES);
	}

	private static int ovens(int items, int furnaces) {
		return Math.clamp((items + SHARE - 1) / SHARE, 1, Math.min(MAX_FURNACES, Math.max(1, furnaces)));
	}

	/** How much of a fuel that smelts this many each it takes, as every load starts a new piece. */
	static int pieces(int items, int furnaces, double each) {
		int ovens = ovens(items, furnaces);
		int pieces = 0;
		for (int i = 0; items > 0; i++) {
			int free = ovens - i % ovens;
			int share = Math.min(STACK, (items + free - 1) / free);
			pieces += (int) Math.ceil(share / each);
			items -= share;
		}
		return pieces;
	}

	private int collected() {
		return bag.count(s -> s.is(result)) - before;
	}

	private int ready() {
		long time = terrain.level.getGameTime();
		return ovens.stream().filter(o -> o.load != null).mapToInt(o -> o.load.done(time)).sum();
	}

	@Override
	String status() {
		int lit = (int) ovens.stream().filter(o -> o.load != null).count();
		int wait = current != null || lit == 0 ? 0 : Math.max(0, now - collected() - ready() + lit - 1) / lit * SMELT_TICKS / 20;
		if (now == 0) {
			return "Filling furnaces with " + Rules.name(input == null ? result : input);
		}
		return "Smelting " + Rules.name(result) + " " + collected() + "/" + now + (wait > 0 ? ", ready in " + wait + " s" : "");
	}

	@Override
	boolean usesScreen() {
		return true;
	}

	@Override
	void tick() {
		if (!begun) {
			begun = true;
			for (int i = left == 0 ? 0 : Math.min(most, ovens(left, available(pilot))); i > 0; i--) {
				ovens.add(new Oven(new Station(pilot, this::unused, Items.FURNACE), null));
			}
		}
		if (current != null) {
			serve();
			return;
		}
		Oven idle = left == 0 ? null : ovens.stream().filter(o -> o.load == null).findFirst().orElse(null);
		if (idle != null) {
			visit(idle);
			return;
		}
		int missing = now - collected();
		if (missing <= 0 || ovens.stream().allMatch(o -> o.load == null)) {
			int rest = ovens.stream().filter(o -> o.load != null).mapToInt(o -> o.load.count()).sum();
			finish((trouble == null ? "Done:" : trouble) + " smelted " + collected() + " " + Rules.name(result) + (rest > 0 ? ", and " + rest + " more are in the furnaces" : "") + ".");
			return;
		}
		int ready = ready();
		if (ready > 0 && ready < missing && waited >= patience) {
			now -= missing - ready;
			missing = ready;
		}
		long time = terrain.level.getGameTime();
		if (ready >= missing || ovens.stream().allMatch(o -> o.load == null || o.load.over(time))) {
			visit(ovens.stream().filter(o -> o.load != null).max(java.util.Comparator.comparingInt(o -> o.load.done(time))).orElseThrow());
			return;
		}
		waited++;
	}

	private void visit(Oven oven) {
		current = oven;
		emptied = false;
		unseen = 0;
	}

	private boolean unused(BlockPos pos) {
		return terrain.placed.contains(pos) && terrain.state(pos).is(Blocks.FURNACE) && !pilot.burning.containsKey(pos)
				&& ovens.stream().noneMatch(o -> pos.equals(o.station.pos));
	}

	private void leave() {
		ovens.remove(current);
		current = null;
		if (ovens.isEmpty()) {
			finish("Could not use a furnace.");
		}
	}

	private void set(Load load) {
		current.load = load;
		if (load == null) {
			pilot.burning.remove(current.station.pos);
		} else {
			pilot.burning.put(current.station.pos, load);
		}
	}

	private void serve() {
		BlockPos pos = current.station.pos;
		if (current.load != null && terrain.loaded(pos) && !terrain.state(pos).is(Blocks.FURNACE)) {
			// Somebody took it down. The world here may only be a moment behind, though.
			if (++unseen > 20 + 2 * bag.answer()) {
				pilot.burning.remove(pos);
				leave();
			}
			return;
		}
		switch (current.station.tick()) {
			case FAILED -> {
				if (current.load != null) {
					// What is in there comes out when the furnace is taken down.
					pilot.unusable.add(pos);
				}
				leave();
				return;
			}
			case BUSY -> {
				return;
			}
			default -> { }
		}
		if (!(terrain.player.containerMenu instanceof AbstractFurnaceMenu menu)) {
			terrain.player.closeContainer();
			return;
		}
		if (slots.tick()) {
			return;
		}
		long time = terrain.level.getGameTime();
		int waiting = menu.getSlot(AbstractFurnaceMenu.INGREDIENT_SLOT).getItem().getCount();
		if (!emptied) {
			emptied = true;
			slots.reset();
			if (menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).hasItem()) {
				slots.shift(AbstractFurnaceMenu.RESULT_SLOT);
			}
			if (waiting > 0) {
				int covered = menu.isLit() || menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).hasItem() ? waiting : fuel(menu, waiting);
				if (covered == 0) {
					// Nothing left to burn. Take the rest back out.
					slots.shift(AbstractFurnaceMenu.INGREDIENT_SLOT);
					left = 0;
					trouble = "Ran out of fuel,";
					set(null);
				} else {
					set(new Load(result, waiting, covered, time - (long) (menu.getBurnProgress() * SMELT_TICKS)));
				}
			} else if (left > 0) {
				// Shared between those that are free.
				int free = (int) ovens.stream().filter(o -> o.load == null || o == current).count();
				int share = Math.min(STACK, (left + free - 1) / free);
				int missing = slots.put(menu, input, AbstractFurnaceMenu.INGREDIENT_SLOT, share);
				int covered = missing == share ? 0 : fuel(menu, share - missing);
				if (covered == 0) {
					trouble = missing == share ? "Ran out of " + Rules.name(input) + "," : "Ran out of fuel,";
					left = 0;
					slots.reset();
					set(null);
				} else {
					left -= share - missing;
					lit = true;
					set(new Load(result, share - missing, covered, time));
				}
			} else {
				set(null);
			}
			return;
		}
		int rest = menu.getSlot(AbstractFurnaceMenu.RESULT_SLOT).getItem().getCount();
		if (bag.full() && rest > 0) {
			trouble = CraftTask.FULL;
			left = 0;
			now = 0;
			set(new Load(result, rest + waiting, rest + waiting, time - (long) rest * SMELT_TICKS));
		}
		terrain.player.closeContainer();
		if (current.load != null) {
			// The same one again next time, with all its tries.
			current.station = new Station(pilot, pos);
		}
		current = null;
	}
	/** Puts in fuel for this many items. When no kind is enough by itself, starts with the one that lasts longest. Returns how many it will do. */
	private int fuel(AbstractFurnaceMenu menu, int items) {
		Item best = null;
		int bestCover = 0;
		for (Map.Entry<String, Double> fuel : FUELS.entrySet()) {
			Item item = Rules.item(fuel.getKey());
			int spare = item == input ? 0 : bag.count(s -> s.is(item) && Bag.material(s)) - keep.applyAsInt(item);
			int cover = (int) Math.min(items, Math.floor(Math.max(0, spare) * fuel.getValue()));
			if (cover > bestCover) {
				best = item;
				bestCover = cover;
			}
		}
		if (best == null) {
			// Nothing in the bag, but there may be some in here already.
			net.minecraft.world.item.ItemStack there = menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).getItem();
			return (int) Math.min(items, Math.floor(there.getCount() * FUELS.getOrDefault(Bag.id(there), 0.0)));
		}
		if (menu.getSlot(AbstractFurnaceMenu.FUEL_SLOT).hasItem()) {
			slots.shift(AbstractFurnaceMenu.FUEL_SLOT);
		}
		int pieces = (int) Math.ceil(bestCover / FUELS.get(Rules.name(best)));
		slots.put(menu, best, AbstractFurnaceMenu.FUEL_SLOT, Math.min(pieces, STACK));
		return bestCover;
	}
}