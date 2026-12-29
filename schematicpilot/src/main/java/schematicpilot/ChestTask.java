package schematicpilot;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;

/** Visits the chests the player pointed out, to look inside, take things out or put spare things away. */
final class ChestTask extends Task {
	/** From this far, look for a route to a chest itself. */
	private static final double NEAR = 24;
	private static final double STRETCH = 28;
	private static final int MAX_LOST = 3;
	private static final int MAX_UNCOVERING = 200;

	private final Project project;
	private final Map<BlockPos, Map<Item, Integer>> chests;
	private final Map<Item, Integer> take;
	/** Slots of the bag to be emptied, worked out again at every chest. */
	private final Supplier<Set<Integer>> store;
	private final Slots slots;
	private final Deque<BlockPos> route = new ArrayDeque<>();
	/** Further than this a chest may not even be loaded, and no route is searched that far. */
	private static final double FAR = 40;
	private Station station;
	private Task walk;
	private boolean clicked;
	/** Of all clicks so far those before this window opened, and the ticks since the last one in it. */
	private int before;
	private int still;
	/** Those that showed nothing of what was in them the last time, and were opened once more for that. */
	private final Set<BlockPos> doubted = new java.util.HashSet<>();
	private int skipped;
	private int moved;
	private int lost;
	/** It went for this one straight away through the air, from however far. */
	private BlockPos direct;
	private static final double FLIGHT = 96;
	/** Takes out everything there is. */
	private boolean all;
	/** Takes only fuel, out of furnaces. */
	private boolean coal;
	/** Something goes into the chest first, or out onto the ground when the chest is full as well. */
	private Supplier<Set<Integer>> trades;
	private int traded;

	/**
	 * @param project knows the chests and what was last seen in them, or null where nothing was seen yet
	 * @param take what to take out
	 * @param store what to put in, or null for nothing
	 */
	ChestTask(Pilot pilot, Project project, Predicate<Map<Item, Integer>> visit, Map<Item, Integer> take, Supplier<Set<Integer>> store) {
		this(pilot, project, project.chests, visit, take, store);
	}

	private ChestTask(Pilot pilot, Project project, Map<BlockPos, Map<Item, Integer>> chests, Predicate<Map<Item, Integer>> visit, Map<Item, Integer> take, Supplier<Set<Integer>> store) {
		super(pilot);
		this.project = project;
		this.chests = chests;
		this.take = new HashMap<>(take);
		this.store = store;
		this.slots = new Slots(pilot.mc);
		chests.entrySet().stream().filter(e -> (visit.test(e.getValue()) || crated(e.getKey())) && !project.shut.contains(e.getKey())).map(Map.Entry::getKey)
				.sorted(Comparator.comparingDouble(p -> p.distSqr(terrain.feet()))).forEach(route::add);
	}

	/** Holds something to be taken inside a shulker box. */
	private boolean crated(BlockPos chest) {
		return project.boxes() && project.crates.getOrDefault(chest, Map.of()).keySet().stream().anyMatch(i -> take.getOrDefault(i, 0) > 0);
	}

	/** Looks inside the chests that were not opened yet. */
	static ChestTask look(Pilot pilot, Project project, boolean all) {
		if (all) {
			project.shut.clear();
			project.crates.clear();
		}
		return new ChestTask(pilot, project, contents -> all || contents == null, Map.of(), null);
	}

	static ChestTask take(Pilot pilot, Project project, Map<Item, Integer> items) {
		return new ChestTask(pilot, project, contents -> contents == null || items.keySet().stream().anyMatch(contents::containsKey), items, null);
	}

	/** The same for tools. The used-up ones go into the chest for them, and with a full bag there is room for a new one all the same. */
	static ChestTask trade(Pilot pilot, Project project, Map<Item, Integer> tools, Supplier<Set<Integer>> cargo) {
		ChestTask task = take(pilot, project, tools);
		task.trades = cargo;
		return task;
	}

	/** Gets back what a stop left in the furnaces. */
	static ChestTask empty(Pilot pilot, Project project, Map<BlockPos, Map<Item, Integer>> furnaces) {
		ChestTask task = new ChestTask(pilot, project, furnaces, contents -> true, Map.of(), null);
		task.all = true;
		return task;
	}

	/** Takes the coal out of furnaces that stand around and are not in use. What somebody is smelting stays as it is. */
	static ChestTask fuel(Pilot pilot, Project project, Map<BlockPos, Map<Item, Integer>> furnaces) {
		ChestTask task = new ChestTask(pilot, project, furnaces, contents -> true, Map.of(), null);
		task.coal = true;
		return task;
	}

	/** What burns, and is not worth more as anything else. */
	static boolean burns(Item item) {
		return item == net.minecraft.world.item.Items.COAL || item == net.minecraft.world.item.Items.CHARCOAL;
	}

	static ChestTask store(Pilot pilot, Project project, Supplier<Set<Integer>> spare) {
		return new ChestTask(pilot, project, contents -> true, Map.of(), spare);
	}

	/** The same, but past those that are full. */
	static ChestTask store(Pilot pilot, Project project, Supplier<Set<Integer>> spare, Set<BlockPos> full) {
		ChestTask task = store(pilot, project, spare);
		task.route.removeAll(full);
		return task;
	}

	/** Chests, barrels and shulker boxes. */
	static boolean holds(net.minecraft.world.level.block.state.BlockState state) {
		String id = Terrain.id(state);
		return id.endsWith("chest") && !id.equals("ender_chest") || id.equals("barrel") || id.endsWith("shulker_box");
	}

	@Override
	String status() {
		return coal ? "Looking for fuel in furnaces" : take.isEmpty() ? store == null ? "Looking in chests" : "Putting things away" : "Fetching items from chests";
	}

	@Override
	boolean usesScreen() {
		return true;
	}

	@Override
	void tick() {
		if (station == null) {
			if (terrain.player.containerMenu != terrain.player.inventoryMenu) {
				terrain.player.closeContainer();
			}
			if (!sorted) {
				sort();
			}
			if (route.isEmpty() || (store != null && store.get().isEmpty())) {
				finish("Done: moved " + moved + " stacks" + (skipped > 0 ? ", could not open " + skipped + " chests." : "."));
				return;
			}
			if (travel(route.peek())) {
				return;
			}
			BlockPos pos = route.peek();
			boolean gone = terrain.loaded(pos) && !opens(terrain.state(pos));
			if (gone && unseen()) {
				return;
			}
			missing = 0;
			route.poll();
			sorted = false;
			if (gone && coal) {
				return;
			}
			if (gone) {
				pilot.trouble("The chest at " + pos.toShortString() + " is gone, so I will forget about it.");
				pilot.spilled.putIfAbsent(pos, terrain.player.tickCount);
				chests.remove(pos);
				project.crates.remove(pos);
				return;
			}
			station = new Station(pilot, pos);
			clicked = false;
			before = Slots.clicks;
			still = 0;
			uncovering = 0;
		}
		BlockPos at = station.pos;
		if (terrain.player.containerMenu == terrain.player.inventoryMenu && terrain.loaded(at) && !opens(terrain.state(at))) {
			// Something else may stand there now, which must not be clicked.
			if (unseen()) {
				return;
			}
			missing = 0;
			if (coal) {
				station = null;
				walker.cancel();
				return;
			}
			chests.remove(at);
			project.crates.remove(at);
			pilot.spilled.putIfAbsent(at, terrain.player.tickCount);
			station = null;
			walker.cancel();
			pilot.trouble("The chest at " + at.toShortString() + " is gone, so I took it off my list.");
			return;
		}
		if (uncover(at)) {
			return;
		}
		// The server does not answer a click on a chest that cannot open, so it is not worth trying.
		boolean shut = terrain.player.containerMenu == terrain.player.inventoryMenu && terrain.loaded(at) && blocked(at);
		switch (shut ? Station.State.FAILED : station.tick()) {
			case FAILED -> {
				walker.cancel();
				if (!shut && at.equals(direct) && lost == 0 && Math.sqrt(terrain.feet().distSqr(at)) > NEAR) {
					// Not at one go after all. On foot it gets there in stretches.
					lost = 1;
					route.addFirst(at);
					sorted = true;
					station = null;
					return;
				}
				skipped++;
				if (coal) {
					station = null;
					return;
				}
				// Not put, or a chest that was taken off the list meanwhile would come back.
				chests.replace(station.pos, new HashMap<>());
				project.crates.remove(station.pos);
				project.shut.add(station.pos);
				pilot.trouble("I could not open the chest at " + station.pos.toShortString() + (blocked(station.pos) ? ", because there is something on top of it."
						: ". There may be something in the way."));
				station = null;
			}
			case OPEN -> serve(terrain.player.containerMenu);
			default -> { }
		}
	}

	private int missing;
	private boolean sorted;

	/** The nearest one comes next, and those with nothing in them that is still lacking are left out. */
	private void sort() {
		sorted = true;
		if (store == null && !all && !coal && !take.isEmpty()) {
			route.removeIf(p -> chests.get(p) != null && !crated(p) && chests.get(p).keySet().stream().noneMatch(i -> take.getOrDefault(i, 0) > 0));
		}
		List<BlockPos> rest = route.stream().sorted(Comparator.comparingDouble(p -> p.distSqr(terrain.feet()))).toList();
		route.clear();
		route.addAll(rest);
	}

	/** Once off the list a chest is forgotten for good, and the world here may only be a moment behind that of the server. */
	private boolean unseen() {
		return ++missing < 20 + 2 * bag.answer();
	}

	/** Goes most of the way to a chest that is far off, in stretches, because looking for a route all at once only works nearby. */
	private boolean travel(BlockPos chest) {
		double away = Math.sqrt(terrain.feet().distSqr(chest));
		if (away > NEAR && away < FLIGHT && lost == 0 && !walker.active() && terrain.loaded(chest) && !chest.equals(direct) && terrain.flies.getAsBoolean()) {
			direct = chest;
			return false;
		}
		if (away <= NEAR || lost > MAX_LOST) {
			walker.cancel();
			return false;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				lost++;
			}
			return true;
		}
		PathSearch.Goal stretch = PathSearch.closer(chest, Math.max(NEAR - 4, away - (lost == 0 ? walker.stretch(chest, STRETCH) : STRETCH / (lost + 1))));
		walker.start(pilot.site.test(chest) ? stretch : PathSearch.outside(stretch, pilot.site), true, Bag::scaffold);
		return true;
	}

	/** Takes its own climbing block off the lid, one the last climb left there. */
	private boolean uncover(BlockPos chest) {
		BlockPos lid = chest.above();
		if (terrain.player.containerMenu != terrain.player.inventoryMenu || !terrain.placed.contains(lid) || uncovering > MAX_UNCOVERING) {
			return false;
		}
		if (terrain.passable(lid)) {
			terrain.gone(lid);
			return false;
		}
		if (walker.active()) {
			walker.tick();
			return true;
		}
		uncovering++;
		if (!PathSearch.canReach(terrain, lid)) {
			walker.start(PathSearch.reach(terrain, List.of(lid)), true, Bag::scaffold);
		} else if (hands.dig(lid) == Hands.Result.FAILED) {
			uncovering = MAX_UNCOVERING + 1;
		}
		return true;
	}

	private int uncovering;

	private boolean blocked(BlockPos pos) {
		var state = terrain.state(pos);
		return state.getBlock() instanceof ChestBlock && (ChestBlock.isChestBlockedAt(terrain.level, pos)
				|| !"single".equals(Rules.value(state, "type")) && ChestBlock.isChestBlockedAt(terrain.level, ChestBlock.getConnectedBlockPos(pos, state)));
	}

	/** Chests, and furnaces while those are being emptied. */
	private boolean opens(net.minecraft.world.level.block.state.BlockState state) {
		return coal ? Terrain.id(state).equals("furnace") : holds(state) || all && Terrain.id(state).equals("furnace");
	}

	private void serve(AbstractContainerMenu menu) {
		if (slots.tick()) {
			return;
		}
		if (coal) {
			boolean idle = menu instanceof net.minecraft.world.inventory.AbstractFurnaceMenu furnace && !furnace.isLit()
					&& !menu.getSlot(net.minecraft.world.inventory.AbstractFurnaceMenu.INGREDIENT_SLOT).hasItem();
			if (!clicked && idle && burns(menu.getSlot(net.minecraft.world.inventory.AbstractFurnaceMenu.FUEL_SLOT).getItem().getItem())) {
				clicked = true;
				slots.reset();
				slots.shift(net.minecraft.world.inventory.AbstractFurnaceMenu.FUEL_SLOT);
				moved++;
				return;
			}
			terrain.player.closeContainer();
			station = null;
			return;
		}
		if (!clicked) {
			Map<Item, Integer> seen = Slots.contents(menu, s -> !(s.container instanceof net.minecraft.world.entity.player.Inventory));
			Map<Item, Integer> known = chests.get(station.pos);
			boolean strange = known != null && !known.isEmpty() && java.util.Collections.disjoint(known.keySet(), seen.keySet());
			Pilot.debug("chest at " + station.pos.toShortString() + ", window " + menu.containerId + " state " + menu.getStateId() + ": " + seen.size() + " kinds"
					+ (strange ? ", and nothing of the " + known.size() + " that were in it" : ""));
			if (strange && doubted.add(station.pos)) {
				// What it writes down now it believes for the rest of the build. A full chest was taken for an empty one like that, so it looks twice.
				terrain.player.closeContainer();
				station = new Station(pilot, station.pos);
				before = Slots.clicks;
				return;
			}
			if (trades != null && traded < 2 && menu.slots.stream().anyMatch(s -> !(s.container instanceof net.minecraft.world.entity.player.Inventory) && fetches(s.getItem()))) {
				boolean away = traded++ == 0;
				Set<Integer> out = away ? bag.usedUp() : new java.util.TreeSet<>();
				if (away) {
					out.addAll(trades.get());
				}
				if (out.isEmpty() && bag.full()) {
					out = Set.of(bag.ballast());
				}
				slots.reset();
				for (Slot slot : menu.slots) {
					if (Slots.ofBag(slot) && out.contains(slot.getContainerSlot())) {
						Pilot.debug("making room for a new tool: " + slot.getItem().getCount() + " " + Bag.id(slot.getItem()) + (away ? " into the chest" : " onto the ground"));
						if (away) {
							slots.shift(slot.index);
						} else {
							slots.drop(slot.index);
						}
					}
				}
				return;
			}
			clicked = true;
			slots.reset();
			Set<Integer> spare = store == null ? Set.of() : store.get();
			Set<Item> filled = new java.util.HashSet<>();
			for (Slot slot : menu.slots) {
				ItemStack stack = slot.getItem();
				if (stack.isEmpty()) {
					continue;
				}
				boolean mine = slot.container instanceof net.minecraft.world.entity.player.Inventory;
				int needed = take.getOrDefault(stack.getItem(), 0);
				if (!mine && (all || fetches(stack))) {
					Slot begun = all || !filled.add(stack.getItem()) ? null : begun(menu, stack);
					if (begun != null && begun.getItem().getMaxStackSize() - begun.getItem().getCount() < stack.getCount()) {
						slots.fill(slot.index, begun.index);
						take.put(stack.getItem(), needed - begun.getItem().getMaxStackSize() + begun.getItem().getCount());
						moved++;
						continue;
					}
					slots.shift(slot.index);
					take.put(stack.getItem(), needed - stack.getCount());
					moved++;
				} else if (mine && Slots.ofBag(slot) && spare.contains(slot.getContainerSlot())) {
					slots.shift(slot.index);
					moved++;
				}
			}
			crates(menu, true);
			return;
		}
		if (Slots.clicks != before && ++still <= bag.answer()) {
			// What the server puts right only arrives here as long as the window is open, and what the chest holds now is believed from here on.
			return;
		}
		crates(menu, false);
		chests.replace(station.pos, Slots.contents(menu, s -> !(s.container instanceof net.minecraft.world.entity.player.Inventory)));
		terrain.player.closeContainer();
		station = null;
	}

	/** A stack of the same in the bag that is not full yet. */
	private static Slot begun(AbstractContainerMenu menu, ItemStack stack) {
		for (Slot slot : menu.slots) {
			ItemStack mine = slot.getItem();
			if (Slots.ofBag(slot) && ItemStack.isSameItemSameComponents(mine, stack) && mine.getCount() < mine.getMaxStackSize()) {
				return slot;
			}
		}
		return null;
	}

	private boolean fetches(ItemStack stack) {
		return take.getOrDefault(stack.getItem(), 0) > 0 && (Bag.material(stack) || Bag.sparePickaxe(stack) || Bag.spareShovel(stack) || Bag.spareAxe(stack));
	}

	/** What is still lacking may lie in shulker boxes in here. Those come along as they are, and are unpacked where it is needed. */
	private void crates(AbstractContainerMenu menu, boolean fetch) {
		Map<Item, Integer> held = new HashMap<>();
		for (Slot slot : menu.slots) {
			ItemStack stack = slot.getItem();
			if (slot.container instanceof net.minecraft.world.entity.player.Inventory || !BoxTask.box(stack)) {
				continue;
			}
			List<ItemStack> inside = Bag.contents(stack).filter(Bag::material).toList();
			if (fetch && project.boxes() && inside.stream().anyMatch(s -> take.getOrDefault(s.getItem(), 0) > 0)) {
				slots.shift(slot.index);
				inside.forEach(s -> take.computeIfPresent(s.getItem(), (item, count) -> count - s.getCount()));
				moved++;
			}
			inside.forEach(s -> held.merge(s.getItem(), s.getCount(), Integer::sum));
		}
		if (!fetch) {
			project.crates.put(station.pos, held);
		}
	}
}