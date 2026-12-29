package schematicpilot;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Uses a shulker box the player carries: puts it down, moves things out of it or into it, and takes it along again.
 * The box goes right under the player's feet. When it is dug out from on top, the item cannot get past them and off a wall.
 * The order of steps is that of TaskPilot's Packer.
 */
final class BoxTask extends Task {
	private enum Step { PLACE, MOVE, TAKE, FETCH }

	static final int SLOTS = 27;
	private static final int STEP_LIMIT = 500;
	private static final int TRIES = 4;
	/** How long the item may take to be in the bag after the box was dug out. */
	private static final int APPEARS = 200;
	/** Slots that stay free for the box, and for what drops nearby before it is back in the bag. */
	private static final int KEEP_FREE = 3;
	static final String LOST = "I could not pick my shulker box up again.";
	private static final int FETCH_RADIUS = 10;
	/** The box itself, and the lid that lifts the player by half a block. */
	private static final int HEADROOM = 4;

	/** What to take out, or null when things go in. */
	private final Map<Item, Integer> take;
	private final Predicate<ItemStack> store;
	private final ItemStack box;
	private final Slots slots;
	private Step step;
	private int ticks;
	private int tries;
	private int had;
	private BlockPos spot;
	private Station station;
	private boolean clicked;
	private int moved;
	/** What comes out before anything else. */
	private Set<Item> first = Set.of();

	private BoxTask(Pilot pilot, ItemStack box, Map<Item, Integer> take, Predicate<ItemStack> store, BlockPos standing) {
		super(pilot);
		this.box = box == null ? ItemStack.EMPTY : box.copy();
		this.take = take == null ? null : new HashMap<>(take);
		this.store = store;
		this.slots = new Slots(pilot.mc);
		this.spot = standing;
		this.had = count() + (standing == null ? 0 : 1);
		this.step = standing == null ? Step.PLACE : Step.TAKE;
	}

	static BoxTask take(Pilot pilot, Map<Item, Integer> items) {
		return take(pilot, items, items.keySet());
	}

	/** Gets things out of the box that holds most of them, among those with something that is lacking right now. */
	static BoxTask take(Pilot pilot, Map<Item, Integer> items, Set<Item> lacking) {
		ItemStack best = null;
		int most = 0;
		for (ItemStack stack : pilot.terrain.player.getInventory().getNonEquipmentItems()) {
			if (!box(stack)) {
				continue;
			}
			Map<Item, Integer> held = new HashMap<>();
			Bag.contents(stack).filter(Bag::material).forEach(s -> held.merge(s.getItem(), s.getCount(), Integer::sum));
			int useful = held.entrySet().stream().mapToInt(e -> Math.min(e.getValue(), items.getOrDefault(e.getKey(), 0))).sum();
			if (useful > most && lacking.stream().anyMatch(held::containsKey)) {
				best = stack;
				most = useful;
			}
		}
		BoxTask task = new BoxTask(pilot, best, items, null, null);
		task.first = Set.copyOf(lacking);
		return task;
	}

	/** Puts things into this box. */
	static BoxTask store(Pilot pilot, ItemStack box, Predicate<ItemStack> things) {
		return new BoxTask(pilot, box, null, things, null);
	}

	/** Picks up one that was left standing when a job ended halfway. */
	static BoxTask fetch(Pilot pilot, BlockPos standing) {
		return new BoxTask(pilot, null, null, null, standing);
	}

	static boolean box(ItemStack stack) {
		return stack.is(ItemTags.SHULKER_BOXES);
	}

	static boolean box(BlockState state) {
		return state.is(BlockTags.SHULKER_BOXES);
	}

	/** Where one lies around. */
	static Optional<BlockPos> lying(Terrain terrain) {
		return terrain.level.getEntitiesOfClass(ItemEntity.class, terrain.player.getBoundingBox().inflate(FETCH_RADIUS), e -> e.isAlive() && box(e.getItem())).stream()
				.map(e -> rests(terrain, e)).findFirst();
	}

	private int count() {
		int boxes = 0;
		for (ItemStack stack : terrain.player.getInventory().getNonEquipmentItems()) {
			boxes += box(stack) ? stack.getCount() : 0;
		}
		return boxes;
	}

	@Override
	String check() {
		return step == Step.PLACE && box.isEmpty() ? "I carry no shulker box for that." : null;
	}

	@Override
	String status() {
		return step == Step.TAKE || step == Step.FETCH ? "Taking my shulker box along again" : take != null ? "Unpacking a shulker box" : "Packing a shulker box";
	}

	@Override
	boolean usesScreen() {
		return true;
	}

	private void enter(Step next) {
		Pilot.debug("box: " + next + " at " + spot + ", " + count() + " of " + had + " boxes in the bag, moved " + moved);
		step = next;
		ticks = 0;
		tries = 0;
		walker.cancel();
	}

	@Override
	void tick() {
		// Nobody else may dig it out, or nobody would wait for it to drop.
		terrain.ownBox = spot;
		step();
		terrain.ownBox = null;
	}

	private void step() {
		ticks++;
		if (step != Step.MOVE && terrain.player.containerMenu != terrain.player.inventoryMenu) {
			terrain.player.closeContainer();
		}
		switch (step) {
			case PLACE -> place();
			case MOVE -> move();
			case TAKE -> takeAlong();
			case FETCH -> fetch();
		}
	}

	// ---- Putting it down

	private void place() {
		if (spot != null && box(terrain.state(spot)) && terrain.player.onGround()) {
			bag.lent = s -> false;
			terrain.placed.add(spot);
			station = new Station(pilot, spot);
			enter(Step.MOVE);
			return;
		}
		if (walker.active()) {
			if (walker.tick() == Hands.Result.FAILED) {
				spot = null;
				tries++;
			}
			return;
		}
		if (!terrain.player.onGround()) {
			return;
		}
		if (tries > TRIES || ticks > STEP_LIMIT) {
			bag.lent = s -> false;
			finish("I found no place to put my shulker box down.");
			return;
		}
		BlockPos feet = terrain.feet();
		if (!fits(feet) && open(feet)) {
			return;
		}
		if (!fits(feet)) {
			tries++;
			spot = null;
			walker.start(new PathSearch.Goal() {
				@Override
				public boolean reached(BlockPos pos) {
					return fits(pos);
				}

				@Override
				public double estimate(BlockPos pos) {
					return 0;
				}
			}, false, null);
			return;
		}
		tries++;
		spot = feet.immutable();
		bag.lent = this::chosen;
		walker.raise(this::chosen);
	}

	private boolean chosen(ItemStack stack) {
		return ItemStack.isSameItemSameComponents(stack, box);
	}

	/** In a tunnel it takes the ceiling out over its head, as far as that is safe. Returns true while it is busy. */
	private boolean open(BlockPos feet) {
		if (!terrain.state(feet).isAir() || !terrain.anchor(feet.below()) || !terrain.covered(feet) || dug > DIG_LIMIT) {
			return false;
		}
		for (int i = 1; i < HEADROOM; i++) {
			BlockPos pos = feet.above(i);
			if (terrain.state(pos).isAir()) {
				continue;
			}
			if (!terrain.mayBreak(pos) || terrain.state(feet.above(HEADROOM)).getBlock() instanceof net.minecraft.world.level.block.FallingBlock) {
				return false;
			}
			dug++;
			return hands.dig(pos) != Hands.Result.FAILED;
		}
		return false;
	}

	private static final int DIG_LIMIT = 400;
	private int dug;

	/** Room to stand on the box while its lid is up, on a floor that will be there when it is gone again. */
	private boolean fits(BlockPos pos) {
		if (!terrain.state(pos).isAir() || !terrain.anchor(pos.below())) {
			return false;
		}
		for (int i = 1; i < HEADROOM; i++) {
			if (!terrain.state(pos.above(i)).isAir()) {
				return false;
			}
		}
		for (BlockPos near : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
			// It would wash the item away, or burn it.
			if (terrain.liquid(near)) {
				return false;
			}
		}
		return true;
	}

	// ---- Moving things

	private void move() {
		boolean open = terrain.player.containerMenu != terrain.player.inventoryMenu;
		if (!open && !box(terrain.state(spot))) {
			// The server took it back, or something blew it up.
			terrain.placed.remove(spot);
			enter(Step.FETCH);
			return;
		}
		if (ticks > STEP_LIMIT) {
			terrain.player.closeContainer();
			enter(Step.TAKE);
			return;
		}
		if (!open) {
			// It may have been closed halfway, because something came up.
			slots.reset();
			clicked = false;
		}
		switch (station.tick()) {
			case FAILED -> enter(Step.TAKE);
			case OPEN -> serve(terrain.player.containerMenu);
			default -> { }
		}
	}

	private void serve(AbstractContainerMenu menu) {
		if (slots.tick()) {
			return;
		}
		if (clicked) {
			terrain.player.closeContainer();
			enter(Step.TAKE);
			return;
		}
		clicked = true;
		slots.reset();
		int inBox = (int) menu.slots.stream().filter(s -> !Slots.ofBag(s) && s.hasItem()).count();
		int free = (int) menu.slots.stream().filter(s -> Slots.ofBag(s) && !s.hasItem()).count();
		int room = take != null ? Math.max(Math.min(free - 1, 1), free - KEEP_FREE) : SLOTS - inBox;
		for (Slot slot : menu.slots.stream().sorted(Comparator.<Slot>comparingInt(s -> first.contains(s.getItem().getItem()) ? 0 : 1).thenComparingInt(s -> -s.getItem().getCount())).toList()) {
			ItemStack stack = slot.getItem();
			if (room <= 0) {
				break;
			}
			if (stack.isEmpty() || take != null == Slots.ofBag(slot) || !Bag.material(stack)) {
				continue;
			}
			int wanted = take == null ? 0 : take.getOrDefault(stack.getItem(), 0);
			if (take != null ? wanted > 0 : store != null && store.test(stack)) {
				slots.shift(slot.index);
				if (take != null) {
					take.put(stack.getItem(), wanted - stack.getCount());
				}
				room--;
				moved++;
			}
		}
	}

	// ---- Taking it along

	private void takeAlong() {
		if (!box(terrain.state(spot))) {
			enter(Step.FETCH);
			return;
		}
		if (makeRoom()) {
			return;
		}
		if (walker.active()) {
			walker.tick();
			return;
		}
		boolean above = terrain.feet().equals(spot.above());
		if (!above && tries < TRIES) {
			tries++;
			walker.start(tries < TRIES ? PathSearch.at(spot.above()) : PathSearch.reach(terrain, java.util.List.of(spot)), true, Bag::scaffold);
			return;
		}
		if (above && !walker.center(spot.above(), 0.2)) {
			return;
		}
		if (ticks > STEP_LIMIT || hands.dig(spot) == Hands.Result.FAILED && ++tries > 2 * TRIES) {
			finish("I cannot get at my shulker box at " + spot.toShortString() + " any more. It is still standing there.");
			pilot.trouble(result());
		}
	}

	/** What it picked up meanwhile may have taken the slot the box came from. */
	private boolean makeRoom() {
		return ticks <= STEP_LIMIT && terrain.player.onGround() && (bag.tossJunk(terrain.player.getYRot(), s -> true)
				|| step == Step.FETCH && bag.full() && bag.tossOne(terrain.player.getYRot()));
	}

	private void fetch() {
		if (count() >= had) {
			terrain.placed.remove(spot);
			finish(moved > 0 || take == null && store == null ? "Done: moved " + moved + " stacks." : "The shulker box did not open, or had no room.");
		} else if (box(terrain.state(spot))) {
			// The server had not heard of it being dug out.
			terrain.placed.add(spot);
			enter(Step.TAKE);
		} else if (collecting() || ticks > APPEARS || ticks > 20 && lying(terrain).isPresent()) {
			if (makeRoom()) {
				return;
			}
			if (!collect(BoxTask::box, FETCH_RADIUS)) {
				finish(LOST + " It should lie near " + spot.toShortString() + ".");
				pilot.trouble(result());
			}
		}
	}
}
